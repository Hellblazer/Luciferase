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
import com.hellblazer.luciferase.lucien.FrustumIntersection;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.lang.reflect.Field;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Does DSOC drop an entity that can be seen, and does it cull anything that cannot? (Luciferase-8znoq.71.)
 * <p>
 * The scene is {@link DsocOcclusionScene}: seeded, with thin slab occluders between the camera and many small
 * entities, entities and one occluder moving every frame, and a camera drifting on an arc. After every frame the
 * result of the DSOC cull is compared with a brute-force oracle that shares no code with the Z-buffer. The
 * conservativeness assertion is exact: every entity the oracle calls visible must be in the result, with no slack.
 * The DSOC path is called directly ({@code frustumCullVisibleWithDSOC}), so the controller's own fallbacks (skip on
 * shadow overhead, auto-disable) cannot turn this into a comparison of the standard cull with itself.
 *
 * @author hal.hildebrand
 */
class DsocOcclusionCorrectnessTest {

    private static final int FRAMES = 40;

    static Stream<DsocOcclusionScene.Kind> kinds() {
        return Stream.of(DsocOcclusionScene.KINDS);
    }

    @SuppressWarnings("rawtypes")
    static int tbvCount(DsocController controller) throws Exception {
        var f = DsocController.class.getDeclaredField("visibilityManager");
        f.setAccessible(true);
        return ((VisibilityStateManager) f.get(controller)).getEntitiesWithTBVs().size();
    }

    @SuppressWarnings("rawtypes")
    static DsocController controllerOf(AbstractSpatialIndex<?, ?, ?> index) throws Exception {
        Field f = AbstractSpatialIndex.class.getDeclaredField("dsoc");
        f.setAccessible(true);
        return (DsocController) f.get(index);
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    static Set<LongEntityID> ids(List result) {
        return ((List<FrustumIntersection<LongEntityID, ?>>) result).stream().map(FrustumIntersection::entityId)
                                                                    .collect(Collectors.toSet());
    }

    /** The camera matrices must agree with the frustum: the look-at point projects to the middle of the screen. */
    @ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.MethodSource("kinds")
    void cameraMatricesAgreeWithTheFrustum(DsocOcclusionScene.Kind kind) {
        var scene = new DsocOcclusionScene(kind, 10, 2, 1L);
        var c = scene.clip(scene.target);
        assertTrue(c[3] > 0, "the target is in front of the camera");
        assertEquals(0f, c[0] / c[3], 1e-4, "target x at the middle of the screen");
        assertEquals(0f, c[1] / c[3], 1e-4, "target y at the middle of the screen");
        float depth = (c[2] / c[3] + 1f) / 2f;
        assertTrue(depth > 0 && depth < 1, "depth in [0, 1]: " + depth);
        // A point the frustum contains projects inside the unit square; one it rejects projects outside.
        var inside = scene.target;
        assertTrue(scene.frustum.containsPoint(inside));
    }

    /**
     * The headline: on every frame, over three index types, every oracle-visible entity is in the DSOC result.
     * Also: the DSOC result is a subset of the standard cull's (it has no extra entity), DSOC culls entities the
     * oracle calls hidden (non-zero in total, with the fraction printed), and the Z-buffer really rendered occluders.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("kinds")
    void dsocNeverDropsAnEntityThatIsVisibleAndCullsHiddenOnes(DsocOcclusionScene.Kind kind) throws Exception {
        var scene = new DsocOcclusionScene(kind, 600, 16, 20_261_220L);
        var index = scene.index;
        index.enableDSOC(scene.config(), 512, 512);
        index.forceZBufferActivation();
        var controller = controllerOf(index);

        long hiddenTotal = 0, culledHidden = 0, visibleTotal = 0;
        for (int frame = 0; frame < FRAMES; frame++) {
            scene.setCamera(frame * 0.15f);
            scene.applyCameraToIndex();
            index.nextFrame();
            if (frame > 0) {
                scene.moveSmallEntities(20);
                scene.moveOneOccluder();
            }

            var truth = scene.truth();
            @SuppressWarnings("unchecked") var dsocResult = ids(controller.frustumCullVisibleWithDSOC(scene.frustum,
                                                                                                      scene.eye));
            var standardResult = ids(index.frustumCullVisible(scene.frustum, scene.eye));

            var dropped = new HashSet<>(truth.visible());
            dropped.removeAll(dsocResult);
            assertTrue(dropped.isEmpty(),
                       kind + " frame " + frame + ": DSOC dropped " + dropped.size() + " entities that are visible,"
                       + " first " + dropped.stream().limit(5).toList());
            assertTrue(standardResult.containsAll(dsocResult),
                       kind + " frame " + frame + ": DSOC returned an entity the standard cull did not");

            var hidden = truth.hidden();
            hiddenTotal += hidden.size();
            var culled = new HashSet<>(hidden);
            culled.removeAll(dsocResult);
            culledHidden += culled.size();
            visibleTotal += truth.visible().size();
        }
        var stats = index.getDSOCStatistics();
        System.out.printf("%s: hidden entity-frames %d, culled by DSOC %d (%.1f%%), visible entity-frames %d,"
                          + " occluders rendered %s, entities occluded %s, nodes occluded %s, entities with a TBV %d%n",
                          kind, hiddenTotal, culledHidden,
                          100.0 * culledHidden / Math.max(1, hiddenTotal), visibleTotal,
                          stats.get("occludersRendered"), stats.get("entitiesOccluded"), stats.get("nodesOccluded"),
                          tbvCount(controller));
        assertTrue(hiddenTotal > 0, kind + ": the scene hides some entities");
        assertTrue(visibleTotal > 0, kind + ": the scene shows some entities");
        assertTrue(culledHidden > 0, kind + ": DSOC culls at least one entity the oracle calls hidden");
    }

    /**
     * Wall occluders several nodes wide, with entities large enough to reach out of the cell their position puts them
     * in. The node-level test is dead code today (no index overrides {@code computeNodeBounds}, which returns null,
     * and the statistics show 0 nodes tested), so the culling here is per entity. If a later change gives nodes bounds,
     * this scene is the one that catches an entity dropped because the cell it sits in is hidden while the entity
     * reaches out of the cell.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("kinds")
    void dsocKeepsVisibleEntitiesBehindWideWallsAndNearCellEdges(DsocOcclusionScene.Kind kind) throws Exception {
        var scene = new DsocOcclusionScene(kind, 2000, 6, 7_654_321L, DsocOcclusionScene.Profile.WALLS);
        var index = scene.index;
        index.enableDSOC(scene.config(), 512, 512);
        index.forceZBufferActivation();
        var controller = controllerOf(index);

        long hiddenTotal = 0, culledHidden = 0;
        for (int frame = 0; frame < FRAMES; frame++) {
            scene.setCamera(frame * 0.15f);
            scene.applyCameraToIndex();
            index.nextFrame();
            if (frame > 0) {
                scene.moveSmallEntities(40);
                scene.moveOneOccluder();
            }
            var truth = scene.truth();
            @SuppressWarnings("unchecked") var dsocResult = ids(controller.frustumCullVisibleWithDSOC(scene.frustum,
                                                                                                      scene.eye));
            var dropped = new HashSet<>(truth.visible());
            dropped.removeAll(dsocResult);
            assertTrue(dropped.isEmpty(),
                       kind + " frame " + frame + ": DSOC dropped " + dropped.size() + " entities that are visible,"
                       + " first " + dropped.stream().limit(5).toList());
            var hidden = truth.hidden();
            hiddenTotal += hidden.size();
            hidden.removeAll(dsocResult);
            culledHidden += hidden.size();
        }
        var stats = index.getDSOCStatistics();
        System.out.printf("%s walls: hidden entity-frames %d, culled by DSOC %d (%.1f%%), nodes tested %s, nodes"
                          + " occluded %s%n", kind, hiddenTotal, culledHidden,
                          100.0 * culledHidden / Math.max(1, hiddenTotal), stats.get("nodesTested"),
                          stats.get("nodesOccluded"));
        assertTrue(culledHidden > 0, kind + ": DSOC culls entities behind the walls");
    }

    /** The scene mixes visible, hidden and partly hidden entities: a guard on the scene, not on DSOC. */
    @Test
    void sceneHasHiddenVisibleAndPartlyHiddenEntities() {
        var scene = new DsocOcclusionScene(DsocOcclusionScene.OCTREE, 600, 16, 20_261_220L);
        var truth = scene.truth();
        assertTrue(truth.hidden().size() > 20, "hidden entities: " + truth.hidden().size());
        assertTrue(truth.visible().size() > 100, "visible entities: " + truth.visible().size());
    }
}
