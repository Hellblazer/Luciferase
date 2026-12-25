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
 * Leaves are hit down to the deepest level of the format, 21, on the rays cast here. 2 units from the origin a float
 * distance steps by 2.4e-7, half the edge of a depth-21 leaf, so a cell under {@link MollerTrumboreIntersection#SMALL_CELL}
 * is tested from an origin on the ray beside it.
 */
class ESVTDeepLeafTest {

    static final int LEAVES = 200;

    /** How far inside a leaf's faces, in units of its edge, a ray must go for passing that leaf to be a fault. */
    private static final double DEEP      = 0.05;
    private static final int    DEEP_RAYS = 1300;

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

    /** 5000 rays at each of the two deepest levels; the reader before the small-cell origin lost 13 and 174. */
    @Test
    @DisplayName("at depth 20 and 21 every one of 5000 centroid rays hits")
    void theTwoDeepestLevelsAreHit() {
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
        assertTrue(missed[0] == 0 && missed[1] == 0, "missed " + missed[0] + " and " + missed[1] + " of 5000");
    }

    /**
     * From 16 leaf edges away the near face of a deep leaf is less than 1e-5 ahead, under 1e-7 for some rays at depth 21:
     * a least distance on the triangle hit drops it.
     */
    @Test
    @DisplayName("a leaf centroid is hit from 16 leaf edges away down to depth 21")
    void leafCentroidsAreHitFromSixteenLeafEdgesAway() {
        var failures = new ArrayList<String>();
        for (int depth : new int[] { 16, 19, 20, 21 }) {
            var random = new Random(depth);
            int missed = 0, cast = 0;
            for (int seed = 0; seed < 25; seed++) {
                var tree = ScatteredLeafTree.of(depth, LEAVES, 1000 * depth + seed);
                var rays = new float[6 * tree.leaves().size()];
                for (int i = 0; i < tree.leaves().size(); i++) {
                    var target = tree.centroid(i);
                    double x = random.nextGaussian(), y = random.nextGaussian(), z = random.nextGaussian();
                    double length = Math.sqrt(x * x + y * y + z * z), back = 16 * Math.scalb(1.0, -depth);
                    var origin = new double[] { (float) (target[0] + back * x / length),
                                                (float) (target[1] + back * y / length),
                                                (float) (target[2] + back * z / length) };
                    AxisRays.aim(rays, i, origin, target);
                }
                for (int i = 0; i < tree.leaves().size(); i++) {
                    cast++;
                    missed += cast(tree.data(), rays, i).hit ? 0 : 1;
                }
            }
            if (missed != 0) {
                failures.add("depth " + depth + ": missed " + missed + " of " + cast);
            }
        }
        assertTrue(failures.isEmpty(), String.join("; ", failures));
    }

    /**
     * Against brute force at the deep levels: rays in the plane of a leaf face and just off it, at leaf vertices, and
     * through a block of neighbouring leaves. Both bounds are offsets from a leaf's face planes, in units of its edge; at
     * a sharp vertex the leaf itself is up to 4.6 times as far. No reported point is outside every leaf by more than the
     * bound of its depth, which is pinned near what the reader measured. No leaf is passed that the ray enters
     * {@link #DEEP} deep: a Kuhn tetrahedron's inradius is 0.207 of its edge, so a leaf shrunk by that much is still
     * there, and at each depth at least {@link #DEEP_RAYS} of the 5000 rays enter one. Rays in a face plane enter none,
     * so this says nothing about them.
     */
    @Test
    @DisplayName("at depth 11 to 21 hits are by a leaf's face planes and no leaf entered 0.05 deep is passed")
    void deepHitsAreWhereTheLeavesAre() {
        var failures = new ArrayList<String>();
        for (int depth = 11; depth <= 21; depth++) {
            double within = depth <= 17 ? 0.05 : depth <= 19 ? 0.1 : depth == 20 ? 0.25 : 0.5;
            int entered = 0;
            var tree = ScatteredLeafTree.of(depth, LEAVES, 1000 * depth);
            var oracle = BruteForceOracle.of(tree.data());
            for (double angle : new double[] { 0, 0.01, 0.3 }) {
                entered += againstOracle("face " + angle, depth, within, tree.data(), oracle,
                                         EdgeOnRays.at(oracle, angle, 1000, 7), failures);
            }
            var random = new Random(3);
            var rays = new float[6 * 1000];
            for (int i = 0; i < 1000; i++) {
                var vertex = oracle.vertex(random.nextInt(oracle.leafCount()), random.nextInt(4));
                var origin = new double[] { random.nextFloat() * 4 - 1.5, random.nextFloat() * 4 - 1.5,
                                            random.nextFloat() * 4 - 1.5 };
                AxisRays.aim(rays, i, origin, new double[] { vertex[0], vertex[1], vertex[2] });
            }
            entered += againstOracle("vertex", depth, within, tree.data(), oracle, rays, failures);

            int grid = 1 << depth;
            var voxels = new ArrayList<Point3i>();
            for (int x = -2; x < 2; x++) {
                for (int y = -2; y < 2; y++) {
                    for (int z = -2; z < 2; z++) {
                        voxels.add(new Point3i(grid / 2 + x, grid / 2 + y, grid / 2 + z));
                    }
                }
            }
            var data = new ESVTBuilder(ESVTBuilder.NO_CONTOURS).buildFromVoxels(voxels, depth, grid);
            var block = BruteForceOracle.of(data);
            var through = new float[6 * 1000];
            for (int i = 0; i < 1000; i++) {
                var one = block.vertex(random.nextInt(block.leafCount()), random.nextInt(4));
                var other = block.vertex(random.nextInt(block.leafCount()), random.nextInt(4));
                double x = random.nextGaussian(), y = random.nextGaussian(), z = random.nextGaussian();
                double n = Math.sqrt(x * x + y * y + z * z);
                double along = i % 2 == 0 ? 0 : random.nextDouble();
                var target = new double[] { one[0] + along * (other[0] - one[0]), one[1] + along * (other[1] - one[1]),
                                            one[2] + along * (other[2] - one[2]) };
                AxisRays.aim(through, i, new double[] { 0.5 + 2 * x / n, 0.5 + 2 * y / n, 0.5 + 2 * z / n }, target);
            }
            entered += againstOracle("block", depth, within, data, block, through, failures);
            if (entered < DEEP_RAYS) {
                failures.add("depth " + depth + ": only " + entered + " rays enter a leaf deep enough to be passed");
            }
        }
        assertTrue(failures.isEmpty(), String.join("; ", failures));
    }

    /** @return the rays that enter a leaf {@link #DEEP} deep */
    private int againstOracle(String name, int depth, double within, ESVTData data, BruteForceOracle oracle,
                              float[] rays, ArrayList<String> failures) {
        double edge = Math.scalb(1.0, -depth);
        int away = 0, passed = 0, entered = 0;
        for (int i = 0; i < rays.length / 6; i++) {
            var one = java.util.Arrays.copyOfRange(rays, 6 * i, 6 * i + 6);
            var result = cast(data, rays, i);
            double reader = result.hit ? result.t : Double.POSITIVE_INFINITY;
            if (result.hit && !oracle.holds(one, reader, within * edge)) {
                away++;
            }
            double first = oracle.first(one, -DEEP * edge, -1);
            if (Double.isFinite(first)) {
                entered++;
                if (reader > first + 1e-6) {
                    passed++;
                }
            }
        }
        if (away + passed != 0) {
            failures.add(name + " depth " + depth + ": " + away + " hits over " + within + " edge outside every leaf, "
                         + passed + " leaves passed, of " + rays.length / 6);
        }
        return entered;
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
                if (missed != 0) {
                    failures.add("depth " + depth + (contoured ? " contoured" : " plain") + ": " + missed
                                 + " of 200 rays miss the block");
                }
            }
        }
        assertTrue(failures.isEmpty(), String.join("; ", failures));
    }
}
