// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.traversal;

import com.hellblazer.luciferase.esvt.builder.ESVTBuilder;
import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.core.ESVTNodeUnified;
import com.hellblazer.luciferase.esvt.inspect.InspectionRays;
import com.hellblazer.luciferase.esvt.inspect.SeededScene;
import com.hellblazer.luciferase.esvt.traversal.ESVTTraversalSink.Event;
import com.hellblazer.luciferase.esvt.traversal.ESVTTraversalSink.Step;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The traversal sink observes and does not change the cast, and its steps account for every child slot. */
class ESVTTraversalSinkTest {

    private static final int RAYS = 600;

    private static List<ESVTData> scenes() {
        var voxels = SeededScene.voxels("spheres", 11, 32, 4);
        var scatter = SeededScene.voxels("scatter", 5, 32, 300);
        return List.of(new ESVTBuilder().buildFromVoxels(voxels, 5, 32),
                       new ESVTBuilder(ESVTBuilder.NO_CONTOURS).buildFromVoxels(scatter, 5, 32), farPointerTree());
    }

    /** A root of one type whose second node is far, so child indices go through the far-pointer table. */
    private static ESVTData farPointerTree() {
        var nodes = new ESVTNodeUnified[6];
        for (int i = 0; i < nodes.length; i++) {
            nodes[i] = new ESVTNodeUnified();
        }
        nodes[0].setChildMask(0x01);
        nodes[0].setChildPtr(2);
        nodes[2].setChildMask(0x01);
        nodes[2].setLeafMask(0x01);
        nodes[2].setFar(true);
        nodes[2].setChildPtr(0);
        return ESVTData.builder().nodes(nodes).farPointers(new int[] { 3 }).rootType(0).maxDepth(3).leafCount(4)
                       .internalCount(2).build();
    }

    /** Seeded rays, then the same rays from 100 times as far, which the traversal moves toward the cube first. */
    private static List<ESVTRay> rays() {
        var packed = InspectionRays.seeded(42, RAYS);
        var rays = new ArrayList<ESVTRay>();
        for (float back : new float[] { 0f, 100f }) {
            for (int i = 0; i < RAYS; i++) {
                int at = i * 6;
                rays.add(new ESVTRay(packed[at] - back * packed[at + 3], packed[at + 1] - back * packed[at + 4],
                                     packed[at + 2] - back * packed[at + 5], packed[at + 3], packed[at + 4],
                                     packed[at + 5]));
            }
        }
        rays.add(new ESVTRay(2, 2, 2, 1, 1, 1)); // away from the cube
        return rays;
    }

    private static ESVTResult cast(ESVTTraversal traversal, ESVTRay ray, ESVTData data) {
        return traversal.castRay(ray.copy(), data.nodes(), data.hasContours() ? data.contours() : null,
                                 data.hasFarPointers() ? data.farPointers() : null, 0);
    }

    private static List<Step> explain(ESVTTraversal traversal, ESVTRay ray, ESVTData data) {
        var steps = new ArrayList<Step>();
        traversal.setTraversalSink(steps::add);
        cast(traversal, ray, data);
        traversal.setTraversalSink(null);
        return steps;
    }

    @Test
    void aTracedCastGivesTheUntracedResult() {
        var plain = new ESVTTraversal();
        var traced = new ESVTTraversal();
        var steps = new ArrayList<Step>();
        traced.setTraversalSink(steps::add);
        int hits = 0;
        for (var data : scenes()) {
            for (var ray : rays()) {
                var expected = cast(plain, ray, data);
                var actual = cast(traced, ray, data);
                assertEquals(expected.toString(), actual.toString());
                assertEquals(expected.hit, actual.hit);
                assertEquals(Float.floatToIntBits(expected.t), Float.floatToIntBits(actual.t));
                assertEquals(expected.x, actual.x);
                assertEquals(expected.y, actual.y);
                assertEquals(expected.z, actual.z);
                assertEquals(expected.normal, actual.normal);
                assertEquals(expected.exitFace, actual.exitFace);
                assertEquals(expected.iterations, actual.iterations);
                hits += expected.hit ? 1 : 0;
            }
        }
        assertTrue(hits > 200, "too few hits to say anything: " + hits);
        assertTrue(!steps.isEmpty());
    }

    @Test
    void theSameRayIsExplainedTheSameWayTwice() {
        var data = scenes().getFirst();
        var traversal = new ESVTTraversal();
        for (var ray : rays().subList(0, 100)) {
            assertEquals(explain(traversal, ray, data), explain(new ESVTTraversal(), ray, data));
        }
    }

    @Test
    void everyExpandedNodeAccountsForItsEightSlotsAndTheLastHitIsTheResult() {
        var seen = EnumSet.noneOf(Event.class);
        var traversal = new ESVTTraversal();
        for (var data : scenes()) {
            for (var ray : rays()) {
                var steps = explain(traversal, ray, data);
                var result = cast(new ESVTTraversal(), ray, data);
                Map<Integer, List<Integer>> slots = new HashMap<>();
                var path = new ArrayDeque<Integer>();
                Step lastHit = null;
                for (var step : steps) {
                    seen.add(step.event());
                    if (step.event() == Event.NODE_ENTERED) {
                        assertEquals(null, slots.put(step.nodeIndex(), new ArrayList<>()), "a node expanded twice");
                        path.push(step.nodeIndex());
                    } else if (step.childSlot() >= 0) {
                        slots.get(step.nodeIndex()).add(step.childSlot());
                        boolean present = (step.childMask() & 1 << step.childSlot()) != 0;
                        assertEquals(present, step.event() != Event.CHILD_SKIPPED_EMPTY);
                        assertEquals(present, step.childNodeIndex() >= 0);
                    }
                    if (step.event() == Event.CHILD_HIT) {
                        lastHit = step;
                    }
                }
                slots.forEach((node, reported) -> assertEquals(List.of(0, 1, 2, 3, 4, 5, 6, 7),
                                                               reported.stream().sorted().toList(), "node " + node));
                assertEquals(result.hit, lastHit != null);
                if (result.hit) {
                    assertEquals(result.nodeIndex, lastHit.nodeIndex());
                    assertEquals(result.childIndex, lastHit.childSlot());
                    assertEquals(result.tetType, lastHit.tetType());
                    assertEquals(result.t, lastHit.tEntry(), 4 * Math.ulp(result.t));
                    assertEquals(ESVTTraversal.MAX_DEPTH - 1 - result.scale, lastHit.level());
                }
            }
        }
        // the reasons these scenes are meant to reach; without them the assertions above say little
        assertTrue(seen.containsAll(EnumSet.of(Event.NODE_ENTERED, Event.NODE_RESUMED, Event.CHILD_ENTERED,
                                               Event.CHILD_HIT, Event.CHILD_SKIPPED_EMPTY,
                                               Event.CHILD_SKIPPED_TETRAHEDRON_MISS, Event.CHILD_SKIPPED_CONTOUR_MISS,
                                               Event.CHILD_SKIPPED_PRUNED, Event.RAY_MISSED_CUBE, Event.RAY_REORIGINED)),
                   "reached only " + seen);
    }
}
