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
package com.hellblazer.luciferase.render.tile;

import com.hellblazer.luciferase.esvo.core.ESVORay;
import com.hellblazer.luciferase.esvo.core.ESVOTraversal;
import com.hellblazer.luciferase.esvo.core.ESVOTreeShape;
import com.hellblazer.luciferase.esvo.core.TreeRays;
import com.hellblazer.luciferase.esvo.dag.DAGBuilder;
import com.hellblazer.luciferase.esvo.gpu.beam.Ray;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ESVOCPURenderer#fromDAG} on the output of {@link DAGBuilder} (Luciferase-r8jrw). It read the DAG's words in the
 * layout of the CPU traversal (child mask in bits 0-7, a 24-bit offset in bits 8-31), where the DAG has the leaf mask
 * there and its child pointer indexes a table of absolute node indices; the renderer then walked other nodes than the
 * tree has. The rays are cast through the renderer and through {@link ESVOTraversal} on the tree the DAG was built from.
 */
class ESVOCPURendererDAGTest {

    private static final int RAYS = 2000;

    private static void sameRays(com.hellblazer.luciferase.esvo.core.ESVOOctreeData tree, long seed) {
        var dag = DAGBuilder.from(tree).build();
        var renderer = ESVOCPURenderer.fromDAG(dag, new float[] {0, 0, 0}, new float[] {1, 1, 1}, ESVOTreeShape.of(tree).depth());
        var reference = ESVOTraversal.Tree.of(tree);
        var random = new Random(seed);
        int hits = 0, hitsOnly = 0;
        for (int i = 0; i < RAYS; i++) {
            double theta = random.nextDouble() * 2 * Math.PI, phi = Math.acos(2 * random.nextDouble() - 1);
            float ox = (float) (0.5 + 2.0 * Math.sin(phi) * Math.cos(theta));
            float oy = (float) (0.5 + 2.0 * Math.sin(phi) * Math.sin(theta));
            float oz = (float) (0.5 + 2.0 * Math.cos(phi));
            float tx = 0.05f + 0.9f * random.nextFloat(), ty = 0.05f + 0.9f * random.nextFloat(), tz = 0.05f + 0.9f * random.nextFloat();
            float dx = tx - ox, dy = ty - oy, dz = tz - oz;
            float span = 6.0f / (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
            dx *= span;
            dy *= span;
            dz *= span;
            var expected = ESVOTraversal.castRay(new ESVORay(ox, oy, oz, dx, dy, dz), reference);
            renderer.executeCPU(new Ray[] {new Ray(new Point3f(ox, oy, oz), new Vector3f(dx, dy, dz))}, new int[] {0});
            var actual = renderer.getResult(0);
            boolean hit = actual.isHit();
            var where = "ray " + i + " from (" + ox + "," + oy + "," + oz + ") towards (" + tx + "," + ty + "," + tz + ")";
            assertEquals(expected.hit, hit, "hit: " + where);
            if (hit) {
                hits++;
                assertEquals(expected.t, actual.distance(), 1e-4f, "t: " + where);
            }
            renderer.clearResults();
        }
        assertTrue(hits > 200, "the comparison covers hits: " + hits);
    }

    @Test
    void aDagOfABlockCastsTheRaysOfTheTree() {
        sameRays(TreeRays.block(8, 24, 5), 11L);
    }

    @Test
    void aDagOfASphereWithFarPointersInItsSourceCastsTheRaysOfTheTree() {
        var tree = TreeRays.sphere(11f, 5);
        sameRays(tree, 12L);
    }

    @Test
    void aDagThatUnfoldsToMoreNodesThanTheLimitIsRefusedWithTheReason() {
        var dag = DAGBuilder.from(TreeRays.block(8, 24, 5)).build();
        var thrown = assertThrows(IllegalArgumentException.class,
                                  () -> ESVOCPURenderer.fromDAG(dag, new float[] {0, 0, 0}, new float[] {1, 1, 1}, 5, 50));
        assertTrue(thrown.getMessage().contains("unfolds into more than 50 nodes"), thrown.getMessage());
    }
}
