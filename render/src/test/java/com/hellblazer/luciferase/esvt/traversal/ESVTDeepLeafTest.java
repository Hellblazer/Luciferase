// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.traversal;

import com.hellblazer.luciferase.esvt.builder.ESVTBuilder;
import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.geometry.Point3i;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Leaves are hit down to the deepest level of the format, 21. Every centroid ray hits to depth 19. At 20 and 21 some are
 * lost to the distance along the ray being a float: 2 units from the origin it steps by 2.4e-7, a quarter and a half of
 * the leaf's edge, so the two faces of a cell that the ray crosses near a corner round to one distance, and a cell with
 * no distance between entry and exit is not hit.
 */
class ESVTDeepLeafTest {

    static final int LEAVES = 200;

    private final ESVTTraversal traversal = new ESVTTraversal();

    private ESVTResult cast(ESVTData data, float[] rays, int index) {
        int at = 6 * index;
        var ray = new ESVTRay(rays[at], rays[at + 1], rays[at + 2], rays[at + 3], rays[at + 4], rays[at + 5]);
        return traversal.castRay(ray, data.nodes(), data.hasContours() ? data.contours() : null,
                                 data.hasFarPointers() ? data.farPointers() : null, 0);
    }

    @Test
    @DisplayName("a ray at a leaf's centroid hits, for every depth from 5 to 19")
    void leafCentroidsAreHitAtEveryDepth() {
        var failures = new ArrayList<String>();
        for (int depth = 5; depth <= 19; depth++) {
            var tree = ScatteredLeafTree.of(depth, LEAVES, 100 + depth);
            var oracle = BruteForceOracle.of(tree.data());
            assertEquals(tree.leaves().size(), oracle.leafCount());
            var rays = tree.centroidRays(depth);
            double slack = 2 * Math.scalb(1.0, -depth) + 1e-6;
            int missed = 0, wrong = 0, level = 0;
            for (int i = 0; i < tree.leaves().size(); i++) {
                var result = cast(tree.data(), rays, i);
                if (!result.hit) {
                    missed++;
                    continue;
                }
                var target = tree.centroid(i);
                double dx = target[0] - rays[6 * i], dy = target[1] - rays[6 * i + 1], dz = target[2] - rays[6 * i + 2];
                double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
                // the target, or a leaf in front of it that exact arithmetic meets too: nothing nearer than the first
                // of those, nothing beyond the target
                var one = java.util.Arrays.copyOfRange(rays, 6 * i, 6 * i + 6);
                double first = Math.min(distance, oracle.first(one, 0, -1));
                if (result.t < first - slack || result.t > distance + slack) {
                    wrong++;
                }
                if (ESVTTraversal.MAX_DEPTH - result.scale != depth + 1) {
                    level++;
                }
            }
            if (missed + wrong + level != 0) {
                failures.add("depth " + depth + ": missed " + missed + ", wrong distance " + wrong + ", wrong level "
                             + level + " of " + tree.leaves().size());
            }
        }
        assertTrue(failures.isEmpty(), String.join("; ", failures));
    }

    /** The measured loss of the two deepest levels, on 5000 rays each; the rays and the reader are deterministic. */
    @Test
    @DisplayName("at depth 20 and 21 nearly every centroid ray hits")
    void theTwoDeepestLevelsLoseFewRays() {
        var missed = new int[2];
        for (int depth = 20; depth <= 21; depth++) {
            for (int seed = 0; seed < 25; seed++) {
                var tree = ScatteredLeafTree.of(depth, LEAVES, 1000 * depth + seed);
                var rays = tree.centroidRays(seed);
                for (int i = 0; i < tree.leaves().size(); i++) {
                    missed[depth - 20] += cast(tree.data(), rays, i).hit ? 0 : 1;
                }
            }
        }
        assertTrue(missed[0] <= 13 && missed[1] <= 174, "missed " + missed[0] + " and " + missed[1] + " of 5000");
    }

    /**
     * The builder's trees, with and without contours: a block of voxels at the middle of the model, each about the size
     * of a leaf, seen from around it.
     */
    @Test
    @DisplayName("a block of voxels built at depth 5 to 21 is drawn, with contours and without")
    void builtDeepModelsAreDrawn() {
        var failures = new ArrayList<String>();
        for (int depth : new int[] { 5, 8, 11, 12, 13, 16, 19, 21 }) {
            int grid = 1 << depth;
            var voxels = new ArrayList<Point3i>();
            for (int x = -2; x < 2; x++) {
                for (int y = -2; y < 2; y++) {
                    for (int z = -2; z < 2; z++) {
                        voxels.add(new Point3i(grid / 2 + x, grid / 2 + y, grid / 2 + z));
                    }
                }
            }
            for (var contoured : new boolean[] { false, true }) {
                var builder = contoured ? new ESVTBuilder() : new ESVTBuilder(ESVTBuilder.NO_CONTOURS);
                var data = builder.buildFromVoxels(voxels, depth, grid);
                var random = new Random(depth);
                // the block's centre in the unit cube (voxel i starts at 0.1 + 0.8 i / grid), and half its diagonal
                float centre = 0.5f;
                double reach = 0.8 * 2 / grid * Math.sqrt(3) + 2 * Math.scalb(1.0, -depth) + 1e-6;
                int missed = 0;
                var rays = new float[6];
                for (int i = 0; i < 200; i++) {
                    double x = random.nextGaussian(), y = random.nextGaussian(), z = random.nextGaussian();
                    double length = Math.sqrt(x * x + y * y + z * z);
                    rays[0] = (float) (centre + 2 * x / length);
                    rays[1] = (float) (centre + 2 * y / length);
                    rays[2] = (float) (centre + 2 * z / length);
                    double dx = centre - rays[0], dy = centre - rays[1], dz = centre - rays[2];
                    double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
                    rays[3] = (float) (dx / distance);
                    rays[4] = (float) (dy / distance);
                    rays[5] = (float) (dz / distance);
                    var result = cast(data, rays, 0);
                    if (!result.hit || Math.abs(result.t - distance) > reach) {
                        missed++;
                    }
                }
                // depth 21 loses a few, as theTwoDeepestLevelsLoseFewRays does
                if (missed > (depth == 21 ? 4 : 0)) {
                    failures.add("depth " + depth + (contoured ? " contoured" : " plain") + ": " + missed
                                 + " of 200 rays miss the block");
                }
            }
        }
        assertTrue(failures.isEmpty(), String.join("; ", failures));
    }
}
