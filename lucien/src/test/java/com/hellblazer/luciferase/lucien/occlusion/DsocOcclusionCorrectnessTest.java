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

import com.hellblazer.luciferase.lucien.SmallSpanLimit;
import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.FrustumIntersection;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import javax.vecmath.Point3f;
import java.lang.reflect.Field;
import java.util.Map;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.Random;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Does DSOC drop an entity that can be seen, and does it cull anything that cannot? (Luciferase-8znoq.71.)
 * <p>
 * The scenes are {@link DsocOcclusionScene}s: seeded, with real occluders, entities and one occluder moving every
 * frame, and three camera rigs (a drifting arc, an orbit that rolls and moves its target, and a camera inside the
 * scene that turns on the spot, so entities and occluders straddle the eye plane and some occluders cross the near
 * plane). Each scene runs under ten seeds. After every frame the result of the DSOC cull is compared with:
 * <ul>
 * <li>the standard cull of an identical seeded index that never had DSOC enabled (a subset check; with DSOC on,
 * {@code index.frustumCullVisible} routes to the controller, so it cannot serve as the standard side);</li>
 * <li>an oracle that shares no code with the Z-buffer and none with {@code Frustum3D}: it projects with the camera
 * matrices, and checks line of sight to sampled points of each box;</li>
 * <li>for every entity DSOC does not return, a dense sampler (33 x 33 per face, 257 per edge, corners) that must find
 * no visible point.</li>
 * </ul>
 * The DSOC path is called directly ({@code frustumCullVisibleWithDSOC}), so the controller's own fallbacks (skip on
 * shadow overhead, auto-disable) cannot turn this into a comparison of the standard cull with itself.
 *
 * @author hal.hildebrand
 */
class DsocOcclusionCorrectnessTest {

    /** One scene and how long and how hard to run it. */
    record Scenario(String name, DsocOcclusionScene.Profile profile, DsocOcclusionScene.Rig rig, int small,
                    int occluders, int frames, int smallMoves, int seeds, boolean defer) {
        @Override
        public String toString() {
            return name;
        }
    }

    static final Scenario SLABS  = new Scenario("slabs, arc camera", DsocOcclusionScene.Profile.SLABS,
                                                DsocOcclusionScene.Rig.ARC, 300, 12, 24, 15, 10, false);
    static final Scenario WALLS  = new Scenario("walls, arc camera", DsocOcclusionScene.Profile.WALLS,
                                                DsocOcclusionScene.Rig.ARC, 600, 6, 24, 30, 10, false);
    static final Scenario ORBIT  = new Scenario("slabs, orbiting rolling camera", DsocOcclusionScene.Profile.SLABS,
                                                DsocOcclusionScene.Rig.ORBIT, 300, 12, 24, 15, 10, false);
    static final Scenario INSIDE = new Scenario("boxes all round, camera inside", DsocOcclusionScene.Profile.AROUND,
                                                DsocOcclusionScene.Rig.INSIDE, 300, 14, 24, 15, 10, false);
    static final Scenario NEAR   = new Scenario("near-plane slabs, camera inside", DsocOcclusionScene.Profile.NEAR,
                                                DsocOcclusionScene.Rig.INSIDE, 300, 14, 24, 15, 10, false);
    static final Scenario MOVING = new Scenario("moving entities, deferred moves", DsocOcclusionScene.Profile.SLABS,
                                                DsocOcclusionScene.Rig.ARC, 300, 12, 40, 120, 10, true);
    static final Scenario[] SCENARIOS = { SLABS, WALLS, ORBIT, INSIDE, NEAR, MOVING };

    /**
     * The hidden entity-frames DSOC culls in seed 0 of each scene, in the order of {@link #SCENARIOS}: the figures of
     * {@code lucien/doc/DSOC_CURRENT_STATUS.md}. The scenes are seeded and on the frame clock, so a change here is a
     * change in what DSOC or the index does, and the figures there are to be taken again.
     */
    private static final Map<String, int[]> CULLED = Map.of("Octree", new int[] { 2631, 10286, 564, 157, 20, 4368 },
                                                            "Tetree", new int[] { 2705, 10350, 588, 156, 20, 4266 },
                                                            "Prism", new int[] { 2587, 10242, 543, 140, 21, 4117 },
                                                            "SFCArray, span limit",
                                                            new int[] { 2550, 10183, 553, 133, 17, 4113 },
                                                            "Pyramid, span limit",
                                                            new int[] { 1453, 6771, 213, 98, 12, 2534 });

    static Stream<DsocOcclusionScene.Kind> kinds() {
        return Stream.of(DsocOcclusionScene.KINDS);
    }

    /** The kinds the oracle tests run on: also two whose boxes a small spanning limit files coarser. */
    static Stream<DsocOcclusionScene.Kind> oracleKinds() {
        return Stream.concat(kinds(), Stream.of(DsocOcclusionScene.SFC_LIMITED, DsocOcclusionScene.PYRAMID_LIMITED));
    }

    static Stream<Arguments> kindsAndScenarios() {
        return oracleKinds().flatMap(k -> Stream.of(SCENARIOS).map(sc -> Arguments.of(k, sc)));
    }

    @SuppressWarnings("rawtypes")
    static int tbvCount(DsocController controller) throws Exception {
        return tbvIds(controller).size();
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    static Set<LongEntityID> tbvIds(DsocController controller) throws Exception {
        var f = DsocController.class.getDeclaredField("visibilityManager");
        f.setAccessible(true);
        return ((VisibilityStateManager<LongEntityID>) f.get(controller)).getEntitiesWithTBVs();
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

    /**
     * The camera matrices and the frustum describe one camera: a point that the matrices put clearly inside the view
     * volume is inside the frustum, and one they put clearly outside is outside it, for every rig.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("kinds")
    void cameraMatricesAgreeWithTheFrustum(DsocOcclusionScene.Kind kind) {
        for (var sc : SCENARIOS) {
            var scene = new DsocOcclusionScene(kind, 10, 2, 1L, sc.profile(), sc.rig());
            var random = new Random(99);
            int inside = 0, outside = 0;
            for (int frame = 0; frame < 12; frame++) {
                scene.setCamera(frame * 0.15f);
                var c = scene.clip(scene.target);
                assertTrue(c[3] > 0, sc + ": the target is in front of the camera");
                assertEquals(0f, c[0] / c[3], 1e-3, sc + ": target x at the middle of the screen");
                assertEquals(0f, c[1] / c[3], 1e-3, sc + ": target y at the middle of the screen");
                for (int i = 0; i < 3000; i++) {
                    var p = new Point3f((0.05f + random.nextFloat() * 1.1f) * kind.scale(),
                                        (0.01f + random.nextFloat() * 0.6f) * kind.scale(),
                                        (0.01f + random.nextFloat() * 1.2f) * kind.scale());
                    boolean clearlyIn = scene.inViewByMatrices(p, 1e-3);
                    boolean clearlyOut = !scene.inViewByMatrices(p, -1e-3);
                    boolean frustum = scene.frustum.containsPoint(p);
                    if (clearlyIn) {
                        inside++;
                        assertTrue(frustum, sc + " frame " + frame + ": matrices put " + p + " inside, frustum outside");
                    } else if (clearlyOut) {
                        outside++;
                        assertTrue(!frustum, sc + " frame " + frame + ": matrices put " + p
                                             + " outside, frustum inside");
                    }
                }
            }
            assertTrue(inside > 100 && outside > 100, sc + ": the check saw both sides, in " + inside + " out "
                                                      + outside);
        }
    }

    /**
     * The headline: on every frame, every oracle-visible entity is in the DSOC result, DSOC returns nothing the
     * standard cull would not, and no entity DSOC drops has a visible point under the dense sampler.
     */
    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("kindsAndScenarios")
    void dsocNeverDropsAnEntityThatIsVisible(DsocOcclusionScene.Kind kind, Scenario sc) throws Exception {
        long hiddenDense = 0, culled = 0, visibleTotal = 0, total = 0, standardMisses = 0;
        int deferredSeen = 0, tbvSeen = 0;
        long nodesTested = 0, nodesOccluded = 0;
        for (int seed = 0; seed < sc.seeds(); seed++) {
            long s = 20_261_220L + 7919L * seed;
            // the frame clock, so that the culled counts this prints are the same in every run
            var scene = new DsocOcclusionScene(kind, sc.small(), sc.occluders(), s, sc.profile(), sc.rig()).useFrameClock();
            var plain = new DsocOcclusionScene(kind, sc.small(), sc.occluders(), s, sc.profile(), sc.rig()).useFrameClock();
            assertLimitTookEffect(scene, sc.toString());
            scene.index.enableDSOC(sc.defer() ? scene.configWithDeferral() : scene.config(), 512, 512);
            scene.index.forceZBufferActivation();
            var controller = controllerOf(scene.index);
            for (int frame = 0; frame < sc.frames(); frame++) {
                scene.step(frame, sc.smallMoves(), 1);
                plain.step(frame, sc.smallMoves(), 1);
                var truth = scene.truth();
                deferredSeen = Math.max(deferredSeen, controller.deferredMoveCount());
                var dsocResult = controller.frustumCullVisibleWithDSOC(scene.frustum, scene.eye);
                var dsoc = ids(dsocResult);
                deferredSeen = Math.max(deferredSeen, controller.deferredMoveCount());
                scene.flushRequestedUpdates();
                var standardResult = plain.index.frustumCullVisible(plain.frustum, plain.eye);
                var standard = ids(standardResult);
                var where = kind + " / " + sc + " / seed " + seed + " / frame " + frame;
                recordsAgree(kind, dsocResult, standardResult, where);

                assertTrue(standard.containsAll(dsoc), where + ": DSOC returned "
                                                       + dsoc.stream().filter(i -> !standard.contains(i)).limit(5).toList()
                                                       + " that the standard cull of the same scene did not");
                // The standard cull does no occlusion, so it returns every entity with a sample point in the view
                // volume, hidden behind an occluder or not: an entity whose box reaches into the view volume is
                // returned whatever cell the index filed it in (the cell test alone rejects an entity whose box is
                // larger than its cell).
                var standardMissed = new HashSet<>(truth.inFrustum());
                standardMissed.removeAll(standard);
                standardMisses += standardMissed.size();
                assertTrue(standardMissed.isEmpty(), where + ": the standard cull missed " + standardMissed.size()
                                                     + " entities with a point in the view volume, first "
                                                     + standardMissed.stream().limit(5).toList());
                var dropped = new HashSet<>(truth.visible());
                dropped.retainAll(standard);
                dropped.removeAll(dsoc);
                assertTrue(dropped.isEmpty(), where + ": DSOC dropped " + dropped.size()
                                              + " entities that the oracle sees, first " + dropped.stream().limit(5).toList());
                var droppedAll = new HashSet<>(standard);
                droppedAll.removeAll(dsoc);
                var dense = droppedAll.stream().filter(scene::denseVisible).sorted().limit(5).toList();
                assertTrue(dense.isEmpty(), where + ": DSOC dropped entities with a visible point, first " + dense);

                if (sc.defer()) {
                    // Every entity that holds a TBV after the cull was found hidden or outside the frustum by it, at
                    // the position it has now: none is one that the oracle sees and the standard cull returns.
                    var stale = new HashSet<>(tbvIds(controller));
                    stale.retainAll(truth.visible());
                    stale.retainAll(standard);
                    assertTrue(stale.isEmpty(), where + ": entities with a TBV that are visible: " + stale);
                    tbvSeen += tbvCount(controller);
                }

                if (seed == 0) {
                    // The percentage against the dense oracle: entities the sparse oracle calls hidden and the dense
                    // sampler does not find visible. Every dropped entity is one (asserted above).
                    var hidden = truth.hidden();
                    hidden.retainAll(standard);
                    long hiddenAndKept = hidden.stream().filter(dsoc::contains).filter(i -> !scene.denseVisible(i))
                                               .count();
                    long hiddenAndDropped = hidden.stream().filter(i -> !dsoc.contains(i)).count();
                    hiddenDense += hiddenAndKept + hiddenAndDropped;
                    culled += hiddenAndDropped;
                    visibleTotal += truth.visible().size();
                    total += truth.inFrustum().size();
                }
            }
            scene.assertOnFrameClock(sc.frames());
            plain.assertOnFrameClock(sc.frames());
            var stats = scene.index.getDSOCStatistics();
            nodesTested += ((Number) stats.getOrDefault("nodesTested", 0L)).longValue();
            nodesOccluded += ((Number) stats.getOrDefault("nodesOccluded", 0L)).longValue();
        }
        System.out.printf("%s / %s: dense oracle (seed 0): hidden entity-frames %d, culled by DSOC %d (%.1f%%),"
                          + " visible entity-frames %d, in-volume %d; visible entities the standard cull itself misses, all seeds: %d%n",
                          kind, sc, hiddenDense, culled, 100.0 * culled / Math.max(1, hiddenDense), visibleTotal,
                          total, standardMisses);
        assertTrue(hiddenDense > 0, kind + " / " + sc + ": the scene hides some entities");
        assertTrue(visibleTotal > 0, kind + " / " + sc + ": the scene shows some entities");
        assertEquals(CULLED.get(kind.name())[List.of(SCENARIOS).indexOf(sc)], culled,
                     kind + " / " + sc + ": hidden entity-frames culled by DSOC");
        // The node test ran on every scene, so the 0-drop result above covers it; on the walls scene it culls whole nodes.
        assertTrue(nodesTested > 0, kind + " / " + sc + ": nodes were tested: " + nodesTested);
        if (sc == WALLS) {
            assertTrue(nodesOccluded > 0, kind + " / " + sc + ": whole nodes were occluded: " + nodesOccluded);
        }
        if (sc.defer()) {
            assertTrue(deferredSeen > 0, kind + " / " + sc + ": the scene deferred some moves");
            assertTrue(tbvSeen > 0, kind + " / " + sc + ": hidden entities held TBVs");
        }
    }

    /**
     * DSOC returns what the standard cull returns for the same entity, not only the same ids: distance (to the centre
     * of the box), closest point, visibility type and box. The tolerance is float rounding of coordinates up to the
     * scale of the scene.
     */
    @SuppressWarnings({ "rawtypes", "unchecked" })
    static void recordsAgree(DsocOcclusionScene.Kind kind, List dsocResult, List standardResult, String where) {
        var byId = new java.util.HashMap<LongEntityID, FrustumIntersection<LongEntityID, ?>>();
        for (var r : (List<FrustumIntersection<LongEntityID, ?>>) standardResult) {
            byId.put(r.entityId(), r);
        }
        float tol = 1e-4f * kind.scale();
        for (var d : (List<FrustumIntersection<LongEntityID, ?>>) dsocResult) {
            var st = byId.get(d.entityId());
            if (st == null) {
                continue; // reported by the caller
            }
            assertEquals(st.distanceFromCamera(), d.distanceFromCamera(), tol * 10, where + ": distance of " + d.entityId());
            assertEquals(st.visibilityType(), d.visibilityType(), where + ": visibility type of " + d.entityId());
            assertTrue(st.closestPoint().distance(d.closestPoint()) <= tol,
                       where + ": closest point of " + d.entityId() + " " + d.closestPoint() + " against "
                       + st.closestPoint());
            assertEquals(st.bounds() == null, d.bounds() == null, where + ": bounds presence of " + d.entityId());
            assertEquals(st.content(), d.content(), where + ": content of " + d.entityId());
        }
    }

    /**
     * The shipped entry point, {@code frustumCullVisible}, on the moving scene: activation by the controller itself
     * (no forced Z-buffer), the shadow cull, the valve, deferred moves and their application after each cull. On every
     * frame every oracle-visible entity that the standard cull returns is in the result, and the result's records
     * agree with the standard cull's. DSOC culls something in the scene, so this is not the standard cull compared
     * with itself.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("oracleKinds")
    void theShippedCullDropsNothingOnTheMovingScene(DsocOcclusionScene.Kind kind) throws Exception {
        long culled = 0;
        int deferredSeen = 0;
        for (int seed = 0; seed < 3; seed++) {
            long s = 20_261_220L + 7919L * seed;
            var sc = MOVING;
            var scene = new DsocOcclusionScene(kind, sc.small(), sc.occluders(), s, sc.profile(), sc.rig());
            var plain = new DsocOcclusionScene(kind, sc.small(), sc.occluders(), s, sc.profile(), sc.rig());
            assertLimitTookEffect(scene, "shipped");
            scene.index.enableDSOC(scene.configWithDeferral(), 512, 512);
            var controller = controllerOf(scene.index);
            for (int frame = 0; frame < sc.frames(); frame++) {
                scene.step(frame, sc.smallMoves(), 1);
                plain.step(frame, sc.smallMoves(), 1);
                var truth = scene.truth();
                deferredSeen = Math.max(deferredSeen, controller.deferredMoveCount());
                var result = scene.index.frustumCullVisible(scene.frustum, scene.eye);
                var dsoc = ids(result);
                scene.flushRequestedUpdates();
                var standardResult = plain.index.frustumCullVisible(plain.frustum, plain.eye);
                var standard = ids(standardResult);
                var where = kind + " / shipped / seed " + seed + " / frame " + frame;
                assertTrue(standard.containsAll(dsoc), where + ": DSOC returned an entity the standard cull did not");
                recordsAgree(kind, result, standardResult, where);
                var dropped = new HashSet<>(truth.visible());
                dropped.retainAll(standard);
                dropped.removeAll(dsoc);
                assertTrue(dropped.isEmpty(), where + ": the shipped cull dropped " + dropped.size()
                                              + " entities that the oracle sees, first " + dropped.stream().limit(5).toList());
                var hidden = truth.hidden();
                hidden.retainAll(standard);
                hidden.removeAll(dsoc);
                culled += hidden.size();
            }
        }
        assertTrue(culled > 0, kind + ": the shipped cull culled some hidden entities: " + culled);
        assertTrue(deferredSeen > 0, kind + ": the shipped cull deferred some moves");
    }

    /** On the kinds with a small spanning limit, the scene's occluders are filed as that limit leaves them. */
    private static void assertLimitTookEffect(DsocOcclusionScene scene, String where) {
        var kind = scene.kind;
        if (kind == DsocOcclusionScene.SFC_LIMITED || kind == DsocOcclusionScene.PYRAMID_LIMITED) {
            assertTrue(SmallSpanLimit.spansWithin(scene.index, scene.occluderIds),
                       kind + " / " + where + ": the occluders are spanned within the limit");
            assertTrue(scene.occluderIds.stream()
                                        .anyMatch(id -> SmallSpanLimit.filedCoarser(scene.index, id, kind.level())),
                       kind + " / " + where + ": an occluder filed coarser");
        }
    }

    /** The camera-inside scene really has what it is for: boxes across the eye plane and across the near plane. */
    @Test
    void theCameraInsideSceneHasBoxesAcrossTheEyePlaneAndTheNearPlane() {
        assertCrossings(INSIDE);
    }

    /** The near-plane scene has wide slabs across the near plane (the near plane is 0.001 of the scene size from the eye). */
    @Test
    void theNearPlaneSceneHasOccludersAcrossTheNearPlane() {
        assertCrossings(NEAR);
    }

    private static void assertCrossings(Scenario sc) {
        var scene = new DsocOcclusionScene(DsocOcclusionScene.OCTREE, 300, 14, 20_261_220L, sc.profile(), sc.rig());
        int straddlingOccluders = 0, straddlingEntities = 0, nearCrossing = 0;
        for (int frame = 0; frame < sc.frames(); frame++) {
            scene.setCamera(frame * 0.15f);
            for (var id : scene.truthBounds.keySet()) {
                var b = scene.truthBounds.get(id);
                boolean behind = false, ahead = false, beforeNear = false, pastNear = false;
                for (int i = 0; i < 8; i++) {
                    var c = scene.clip(new Point3f((i & 1) == 0 ? b.getMinX() : b.getMaxX(),
                                                   (i & 2) == 0 ? b.getMinY() : b.getMaxY(),
                                                   (i & 4) == 0 ? b.getMinZ() : b.getMaxZ()));
                    if (c[3] <= 0) {
                        behind = true;
                    } else {
                        ahead = true;
                        if (c[2] / c[3] < -1) {
                            beforeNear = true;
                        } else {
                            pastNear = true;
                        }
                    }
                }
                boolean occluder = b.volume() > scene.minOccluderVolume;
                if (behind && ahead) {
                    if (occluder) {
                        straddlingOccluders++;
                    } else {
                        straddlingEntities++;
                    }
                }
                if (occluder && beforeNear && pastNear) {
                    nearCrossing++;
                }
            }
        }
        if (sc == INSIDE) {
            assertTrue(straddlingOccluders > 5, "occluder-frames across the eye plane: " + straddlingOccluders);
            assertTrue(straddlingEntities > 5, "entity-frames across the eye plane: " + straddlingEntities);
        }
        assertTrue(nearCrossing > 3, "occluder-frames across the near plane: " + nearCrossing);
    }

    /** The scene mixes visible, hidden and partly hidden entities: a guard on the scene, not on DSOC. */
    @Test
    void sceneHasHiddenAndVisibleEntities() {
        var scene = new DsocOcclusionScene(DsocOcclusionScene.OCTREE, 600, 16, 20_261_220L);
        var truth = scene.truth();
        assertTrue(truth.hidden().size() > 20, "hidden entities: " + truth.hidden().size());
        assertTrue(truth.visible().size() > 100, "visible entities: " + truth.visible().size());
    }

    /**
     * What a column-major matrix does (the usual OpenGL memory layout, and what several older tests built): the
     * Z-buffer reads it as its transpose. This characterises the result so that the API document can say it plainly.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("kinds")
    void aTransposedMatrixIsNotRejectedAndTheResultIsMeasured(DsocOcclusionScene.Kind kind) throws Exception {
        int droppedVisible = 0, culledHidden = 0, hidden = 0, visible = 0;
        for (int seed = 0; seed < 3; seed++) {
            var scene = new DsocOcclusionScene(kind, 300, 12, 20_261_220L + seed);
            scene.index.enableDSOC(scene.config(), 512, 512);
            scene.index.forceZBufferActivation();
            var controller = controllerOf(scene.index);
            for (int frame = 0; frame < 12; frame++) {
                scene.step(frame, 15, 1);
                scene.index.updateCamera(DsocOcclusionScene.transpose(scene.viewMatrix),
                                         DsocOcclusionScene.transpose(scene.projectionMatrix), scene.eye);
                var truth = scene.truth();
                var dsoc = ids(controller.frustumCullVisibleWithDSOC(scene.frustum, scene.eye));
                var dropped = new HashSet<>(truth.visible());
                dropped.removeAll(dsoc);
                droppedVisible += dropped.size();
                var h = truth.hidden();
                hidden += h.size();
                h.removeAll(dsoc);
                culledHidden += h.size();
                visible += truth.visible().size();
            }
        }
        System.out.printf("%s transposed matrices: visible entity-frames %d, dropped %d; hidden %d, culled %d%n", kind,
                          visible, droppedVisible, hidden, culledHidden);
        assertTrue(visible > 0 && hidden > 0, "the scenes have visible and hidden entities");
        assertEquals(0, droppedVisible, kind + ": a transposed matrix drops no visible entity");
        assertEquals(0, culledHidden, kind + ": and culls nothing: the occluders project off the screen or behind it");
    }
}
