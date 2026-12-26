// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.occlusion;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.prism.Prism;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The figures of {@code lucien/doc/DSOC_CURRENT_STATUS.md} beside the table that {@link DsocOcclusionCorrectnessTest}
 * asserts: what DSOC culls in seed 0 of each of its scenes under other frame lengths, other {@code Prism} filing limits,
 * a walk that tests the entities nearest box first, and no node test. The scenes are seeded and on the frame clock, so
 * each count is the same in every run; a change in one is a change in what DSOC or the index does, and the figure in the
 * document is to be taken again.
 *
 * @author hal.hildebrand
 */
@Timeout(600)
class DsocFilingFiguresTest {

    private static final long SEED = 20_261_220L;

    private static final int NO_FLOOR = Integer.MAX_VALUE;

    /** A {@code Prism} scene kind that files boxes under another rule than the shipped one. */
    private static DsocOcclusionScene.Kind prism(String name, int limit, int levelsPastBoxSize) {
        return new DsocOcclusionScene.Kind(name, () -> {
            var index = new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), 1.0f, 21);
            try {
                var most = Prism.class.getDeclaredField("mostPrismsPerBox");
                most.setAccessible(true);
                most.setInt(index, limit);
                var past = Prism.class.getDeclaredField("levelsPastBoxSize");
                past.setAccessible(true);
                past.setInt(index, levelsPastBoxSize);
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
            return index;
        }, 1f, (byte) 10);
    }

    private static final DsocOcclusionScene.Kind AT_4_NO_FLOOR = prism("Prism at 4, no floor", 4, NO_FLOOR);
    private static final DsocOcclusionScene.Kind AT_16         = prism("Prism at 16, no floor", 16, NO_FLOOR);

    /** Hidden entity-frames DSOC culls, of those the dense oracle finds hidden. */
    private record Culled(int culled, int hidden) {
        String percent() {
            return String.format(Locale.ROOT, "%.1f%%", 100.0 * culled / hidden);
        }
    }

    private static Culled cull(DsocOcclusionScene.Kind kind, DsocOcclusionCorrectnessTest.Scenario sc, long frameMillis,
                               boolean nearestBoxFirst, boolean nodeTest) throws Exception {
        var scene = new DsocOcclusionScene(kind, sc.small(), sc.occluders(), SEED, sc.profile(), sc.rig())
        .useFrameClock(frameMillis);
        var plain = new DsocOcclusionScene(kind, sc.small(), sc.occluders(), SEED, sc.profile(), sc.rig())
        .useFrameClock(frameMillis);
        var config = sc.defer() ? scene.configWithDeferral() : scene.config();
        scene.index.enableDSOC(nodeTest ? config : config.withEnableNodeOcclusion(false), 512, 512);
        scene.index.forceZBufferActivation();
        var controller = DsocOcclusionCorrectnessTest.controllerOf(scene.index);
        controller.nearestBoxFirst = nearestBoxFirst;
        var culled = 0;
        var hidden = 0;
        for (var frame = 0; frame < sc.frames(); frame++) {
            scene.step(frame, sc.smallMoves(), 1);
            plain.step(frame, sc.smallMoves(), 1);
            var truth = scene.truth();
            var dsoc = DsocOcclusionCorrectnessTest.ids(controller.frustumCullVisibleWithDSOC(scene.frustum, scene.eye));
            scene.flushRequestedUpdates();
            var standard = DsocOcclusionCorrectnessTest.ids(plain.index.frustumCullVisible(plain.frustum, plain.eye));
            var dropped = new HashSet<>(truth.visible());
            dropped.retainAll(standard);
            dropped.removeAll(dsoc);
            assertTrue(dropped.isEmpty(), kind + " / " + sc + " / frame " + frame + ": dropped " + dropped);
            var hiding = truth.hidden();
            hiding.retainAll(standard);
            for (var id : hiding) {
                if (!dsoc.contains(id)) {
                    culled++;
                    hidden++;
                } else if (!scene.denseVisible(id)) {
                    hidden++;
                }
            }
        }
        scene.assertOnFrameClock(sc.frames());
        System.out.printf("DSOC-FIGURE | %s | %s | frame %d ms%s%s | culled %d of %d (%.1f%%)%n", kind, sc, frameMillis,
                          nearestBoxFirst ? " | nearest box first" : "", nodeTest ? "" : " | no node test", culled,
                          hidden, 100.0 * culled / hidden);
        return new Culled(culled, hidden);
    }

    /** One row per kind: the culled counts of the six scenes. */
    private static List<Culled> scenes(DsocOcclusionScene.Kind kind, boolean nearestBoxFirst, boolean nodeTest)
    throws Exception {
        var all = new ArrayList<Culled>();
        for (var sc : DsocOcclusionCorrectnessTest.SCENARIOS) {
            all.add(cull(kind, sc, DsocOcclusionScene.FRAME_MILLIS, nearestBoxFirst, nodeTest));
        }
        return all;
    }

    private static List<Integer> counts(List<Culled> row) {
        return row.stream().map(Culled::culled).toList();
    }

    private static List<String> percents(List<Culled> row) {
        return row.stream().map(Culled::percent).toList();
    }

    @Test
    void theSlabSceneUnderOtherFrameLengths() throws Exception {
        var at16 = new ArrayList<Integer>();
        var shipped = new ArrayList<Integer>();
        for (var millis : new long[] { 0, 1, 4, 16, 100, 1000 }) {
            at16.add(cull(AT_16, DsocOcclusionCorrectnessTest.SLABS, millis, false, true).culled());
            shipped.add(cull(DsocOcclusionScene.PRISM, DsocOcclusionCorrectnessTest.SLABS, millis, false, true)
                        .culled());
        }
        assertEquals(Arrays.asList(2459, 2462, 2462, 2462, 2459, 2459), at16, "at 16, frames of 0, 1, 4, 16, 100, 1000");
        assertEquals(Arrays.asList(2587, 2587, 2587, 2587, 2587, 2587), shipped, "the shipped rule, the same frames");
    }

    @Test
    void theOtherPrismFilingRules() throws Exception {
        assertEquals(List.of(2587, 10242, 543, 140, 21, 4117), counts(scenes(AT_4_NO_FLOOR, false, true)),
                     "at 4 with no floor");
        assertEquals(List.of("65.5%", "93.7%", "45.8%", "39.5%", "26.9%", "61.5%"),
                     percents(scenes(AT_16, false, true)), "at 16 with no floor");
    }

    @Test
    void theEntitiesTestedNearestBoxFirst() throws Exception {
        var octree = counts(scenes(DsocOcclusionScene.OCTREE, true, true));
        assertEquals(octree, counts(scenes(DsocOcclusionScene.TETREE, true, true)), "Tetree");
        assertEquals(octree, counts(scenes(DsocOcclusionScene.PRISM, true, true)), "Prism, the shipped rule");
        var at16 = scenes(AT_16, true, true);
        assertEquals(octree, counts(at16), "Prism at 16");
        assertEquals(List.of("68.5%", "94.4%", "46.2%", "39.5%", "26.9%", "63.9%"), percents(at16),
                     "nearest box first");
    }

    @Test
    void theWalkWithNoNodeTest() throws Exception {
        assertEquals(List.of("65.7%", "93.7%", "44.6%", "39.3%", "25.6%", "63.6%"),
                     percents(scenes(DsocOcclusionScene.OCTREE, false, false)), "Octree");
        assertEquals(List.of("67.5%", "94.3%", "45.2%", "39.0%", "25.6%", "63.4%"),
                     percents(scenes(DsocOcclusionScene.TETREE, false, false)), "Tetree");
        assertEquals(List.of("68.0%", "93.8%", "43.4%", "35.0%", "26.9%", "63.2%"),
                     percents(scenes(DsocOcclusionScene.PRISM, false, false)), "Prism");
    }
}
