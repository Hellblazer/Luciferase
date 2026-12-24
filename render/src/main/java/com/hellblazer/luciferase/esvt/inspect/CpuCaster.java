// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.inspect;

import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.traversal.ESVTRay;
import com.hellblazer.luciferase.esvt.traversal.ESVTTraversal;
import com.hellblazer.luciferase.esvt.traversal.ESVTTraversalSink;

import java.util.ArrayList;
import java.util.List;

/** The CPU reader over one structure. Not for use by two threads at once. */
final class CpuCaster {

    private final ESVTData      data;
    private final ESVTTraversal traversal = new ESVTTraversal();

    CpuCaster(ESVTData data) {
        this.data = data;
    }

    RayHit cast(float[] rays, int index) {
        int at = index * 6;
        var ray = new ESVTRay(rays[at], rays[at + 1], rays[at + 2], rays[at + 3], rays[at + 4], rays[at + 5]);
        var result = traversal.castRay(ray, data.nodes(), data.hasContours() ? data.contours() : null,
                                       data.hasFarPointers() ? data.farPointers() : null, 0);
        if (!result.hit) {
            return new RayHit(false, null, null, null, null, null, null, null, null, result.iterations);
        }
        var parent = data.nodes()[result.nodeIndex];
        int node = parent.getChildIndex(result.childIndex, result.nodeIndex, data.farPointers());
        var normal = result.normal == null ? null : List.of(result.normal.x, result.normal.y, result.normal.z);
        return new RayHit(true, result.t, List.of(result.x, result.y, result.z), normal, node, result.nodeIndex,
                          result.childIndex, (int) result.tetType, ESVTTraversal.MAX_DEPTH - result.scale,
                          result.iterations);
    }

    /** The same cast with the traversal's decisions added to {@code steps}. */
    RayHit explain(float[] rays, int index, List<ESVTTraversalSink.Step> steps) {
        traversal.setTraversalSink(steps::add);
        try {
            return cast(rays, index);
        } finally {
            traversal.setTraversalSink(null);
        }
    }

    List<ESVTTraversalSink.Step> steps(float[] rays, int index) {
        var steps = new ArrayList<ESVTTraversalSink.Step>();
        explain(rays, index, steps);
        return steps;
    }
}
