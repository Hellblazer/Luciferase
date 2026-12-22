/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.esvo.gpu.profiler;

import com.hellblazer.luciferase.esvo.core.ESVORay;
import com.hellblazer.luciferase.esvo.core.ESVOTreeShape;
import com.hellblazer.luciferase.esvo.core.TreeRays;
import com.hellblazer.luciferase.esvo.dag.DAGBuilder;
import com.hellblazer.luciferase.esvo.gpu.beam.RayCoherenceAnalyzer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link RayCoherenceAnalyzer} and {@link CoherenceProfiler} on a DAG built from the output of {@code OctreeBuilder}, a
 * tree with far pointers (Luciferase-r8jrw). They read the DAG's children through {@code DAGOctreeData.resolveChildIndex}
 * (absolute addressing), so the far flag of the builder's layout is gone by then; the test holds them to the walk of the
 * builder tree itself: the analysis follows each ray front to back to the first node without children. In this tree the
 * ray never has to back out of a node, so it visits one node a level and the visit count of a batch is its rays times the
 * depth of the tree plus one.
 */
class CoherenceOnBuilderTreeTest {

    private static ESVORay[] identical(int count) {
        var rays = new ESVORay[count];
        for (int i = 0; i < count; i++) {
            rays[i] = new ESVORay(-1.0f, 0.5f, 0.5f, 1.0f, 0.0f, 0.0f);
        }
        return rays;
    }

    @Test
    void theAnalyzersFollowTheDagOfAFarPointerTreeDownToItsVoxels() {
        var tree = TreeRays.block(4, 60, 6);
        assertTrue(tree.getFarPointers().length > 0, "the tree needs the far-pointer table");
        int levels = ESVOTreeShape.of(tree).depth();
        var dag = DAGBuilder.from(tree).build();
        var rays = identical(4);

        var metrics = new CoherenceProfiler().analyzeDetailed(rays, dag);
        assertEquals(rays.length * (levels + 1), metrics.totalNodeVisits(), "each ray visits the root and one node a level");
        assertEquals(levels + 1, metrics.uniqueNodesVisited(), "and the rays all take the same path");
        assertEquals((rays.length - 1) / (double) rays.length, new RayCoherenceAnalyzer().analyzeCoherence(rays, dag), 1e-9,
                     "every visit after the first ray's is a shared one");
    }
}
