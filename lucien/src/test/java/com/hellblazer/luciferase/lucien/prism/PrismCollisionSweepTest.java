/*
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien.prism;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks {@link PrismCollisionDetector#testPrismPrismCollision} against an independent
 * double-precision separating-axis test. The reference uses no axis-length cull and tests both
 * orientations of every axis through min/max projections, so it does not share the detector's
 * failure modes.
 */
public class PrismCollisionSweepTest {

    /** Gap or overlap smaller than this is treated as touching and not counted either way. */
    private static final double TOLERANCE = 1e-6;

    /**
     * Two level-6 prisms whose centers are 0.011 apart in true clearance. With the SAT maximum
     * seeded at Float.MIN_VALUE the detector reported a collision for this pair.
     */
    @Test
    public void strictlySeparatedLevelSixPairIsNotReportedAsColliding() {
        var a = PrismKey.fromWorldCoordinates(0.2292f, 0.7083f, 0.0859f, 6);
        var b = PrismKey.fromWorldCoordinates(0.2135f, 0.7240f, 0.0703f, 6);

        double gap = referenceGap(a, b);
        assertTrue(gap > 1e-3, "Fixture must be strictly separated, reference gap=" + gap);
        assertFalse(PrismCollisionDetector.testPrismPrismCollision(a, b).collides,
                    "Strictly separated level-6 prisms must not collide (gap=" + gap + ")");
        assertFalse(PrismCollisionDetector.testPrismPrismCollision(b, a).collides,
                    "Collision test must be symmetric (gap=" + gap + ")");
    }

    @Test
    public void sweepLevelSix() {
        assertSweepClean(6, 6, 1001L);
    }

    @Test
    public void sweepLevelEight() {
        assertSweepClean(8, 8, 1002L);
    }

    @Test
    public void sweepLevelTen() {
        assertSweepClean(10, 10, 1003L);
    }

    /** Runs the sweep and asserts it examined separated and overlapping pairs and found no errors. */
    private static void assertSweepClean(int levelA, int levelB, long seed) {
        var r = sweep(levelA, levelB, seed, 60_000);
        assertTrue(r.separated > 500, "Sweep must contain separated pairs: " + r);
        assertTrue(r.overlapping > 500, "Sweep must contain overlapping pairs: " + r);
        assertEquals(0, r.falseCollisions, "separated pairs reported as colliding: " + r);
        assertEquals(0, r.falseNegatives, "overlapping pairs reported as separated: " + r);
    }

    record SweepResult(int levelA, int levelB, int pairs, int separated, int overlapping, int falseCollisions,
                       int falseNegatives) {
    }

    static SweepResult sweep(int levelA, int levelB, long seed, int count) {
        var rand = new Random(seed);
        double reach = 1.0 / (1 << Math.min(levelA, levelB));
        int separated = 0, overlapping = 0, falseCollisions = 0, falseNegatives = 0;
        for (int i = 0; i < count; i++) {
            float x = 0.1f + 0.8f * rand.nextFloat();
            float y = 0.1f + 0.8f * rand.nextFloat();
            float z = 0.1f + 0.8f * rand.nextFloat();
            float x2 = Math.min(0.999f, Math.max(0f, x + (float) ((rand.nextDouble() * 2 - 1) * reach)));
            float y2 = Math.min(0.999f, Math.max(0f, y + (float) ((rand.nextDouble() * 2 - 1) * reach)));
            float z2 = Math.min(0.999f, Math.max(0f, z + (float) ((rand.nextDouble() * 2 - 1) * reach)));
            var a = PrismKey.fromWorldCoordinates(x, y, z, levelA);
            var b = PrismKey.fromWorldCoordinates(x2, y2, z2, levelB);

            double gap = referenceGap(a, b);
            boolean collides = PrismCollisionDetector.testPrismPrismCollision(a, b).collides;
            if (gap > TOLERANCE) {
                separated++;
                if (collides) {
                    falseCollisions++;
                }
            } else if (gap < -TOLERANCE) {
                overlapping++;
                if (!collides) {
                    falseNegatives++;
                }
            }
        }
        return new SweepResult(levelA, levelB, count, separated, overlapping, falseCollisions, falseNegatives);
    }

    /**
     * Signed separation of two right triangular prisms: the largest gap over all separating axes
     * (positive means disjoint, negative is the smallest penetration). For prisms extruded along z the
     * complete SAT axis set is z plus the 2D edge normals of both triangles.
     */
    static double referenceGap(PrismKey a, PrismKey b) {
        var va = PrismGeometry.getVerticesAsFloatArray(a);
        var vb = PrismGeometry.getVerticesAsFloatArray(b);
        double best = gapOnAxis(va, vb, 0, 0, 1);
        for (var v : new float[][][] { va, vb }) {
            for (int i = 0; i < 3; i++) {
                int j = (i + 1) % 3;
                double ex = (double) v[j][0] - v[i][0];
                double ey = (double) v[j][1] - v[i][1];
                double len = Math.hypot(ex, ey);
                best = Math.max(best, gapOnAxis(va, vb, -ey / len, ex / len, 0));
            }
        }
        return best;
    }

    private static double gapOnAxis(float[][] va, float[][] vb, double nx, double ny, double nz) {
        double aMin = Double.POSITIVE_INFINITY, aMax = Double.NEGATIVE_INFINITY;
        double bMin = Double.POSITIVE_INFINITY, bMax = Double.NEGATIVE_INFINITY;
        for (var v : va) {
            double p = v[0] * nx + v[1] * ny + v[2] * nz;
            aMin = Math.min(aMin, p);
            aMax = Math.max(aMax, p);
        }
        for (var v : vb) {
            double p = v[0] * nx + v[1] * ny + v[2] * nz;
            bMin = Math.min(bMin, p);
            bMax = Math.max(bMax, p);
        }
        return Math.max(bMin - aMax, aMin - bMax);
    }

    /** Same sweep over every level 1 through 15, plus a mixed-level pair. */
    @Test
    public void sweepAllLevelsOneThroughFifteen() {
        for (int level = 1; level <= 15; level++) {
            var r = sweep(level, level, 2000L + level, 20_000);
            assertEquals(0, r.falseCollisions, "separated pairs reported as colliding: " + r);
            assertEquals(0, r.falseNegatives, "overlapping pairs reported as separated: " + r);
            assertTrue(r.separated > 500 && r.overlapping > 500, "Sweep must exercise both cases: " + r);
        }
        var mixed = sweep(5, 9, 3000L, 20_000);
        assertEquals(0, mixed.falseCollisions, "separated pairs reported as colliding: " + mixed);
        assertEquals(0, mixed.falseNegatives, "overlapping pairs reported as separated: " + mixed);
    }

    /**
     * The edge-edge SAT axes must not depend on the prism's size. Culling them by the absolute length
     * of the cross product removed every one of them once the edges fell below about 1e-3 (level 6).
     */
    @Test
    public void edgeCrossAxesDoNotDisappearAtDeepLevels() {
        int shallow = edgeAxisCount(1);
        assertTrue(shallow > 0, "Level 1 prisms must have edge-edge axes");
        for (int level = 2; level <= 15; level++) {
            assertEquals(shallow, edgeAxisCount(level), "edge-edge axis count changed at level " + level);
        }
    }

    @Test
    public void edgeCrossAxesAreUnitLength() {
        var a = PrismGeometry.getVerticesAsFloatArray(PrismKey.fromWorldCoordinates(0.3f, 0.3f, 0.3f, 12));
        var b = PrismGeometry.getVerticesAsFloatArray(PrismKey.fromWorldCoordinates(0.31f, 0.3f, 0.3f, 12));
        for (var axis : PrismCollisionDetector.edgeCrossAxes(a, b)) {
            assertEquals(1.0, axis.length(), 1e-5, "axis " + axis);
        }
    }

    private static int edgeAxisCount(int level) {
        var a = PrismGeometry.getVerticesAsFloatArray(PrismKey.fromWorldCoordinates(0.3f, 0.3f, 0.3f, level));
        var b = PrismGeometry.getVerticesAsFloatArray(PrismKey.fromWorldCoordinates(0.3f, 0.3f, 0.3f, level));
        return PrismCollisionDetector.edgeCrossAxes(a, b).size();
    }
}
