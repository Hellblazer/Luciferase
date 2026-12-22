/*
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
import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the standard frustum cull costs on a narrow frustum (Luciferase-8znoq.71).
 * <p>
 * A node the frustum rejects holds entities whose boxes may still reach in, so the cull tests the union of the boxes of
 * a rejected node's entities ({@code Culler.frustumAdmitsNode}). With a narrow frustum most nodes are rejected, so this
 * is where that test costs the most. Two populations, per index type, 10,000 and 50,000 entities, frustums of 3, 12 and
 * 40 degrees:
 * <ul>
 *   <li><b>boxed</b>: the {@link DsocOcclusionScene} entities, boxes 0.006 to 0.02 wide (one in eight a point);</li>
 *   <li><b>points</b>: the same count of entities with no bounds at all, where the box test has nothing to find and
 *   must cost nothing.</li>
 * </ul>
 * The figure is the median over {@link #TRIALS} windows of {@link #CALLS} calls, in milliseconds per call, with the
 * number of entities returned. It prints, and asserts only that the cull ran and returned something. To compare with
 * the cell-only test, run it on the commit before and after the change under test; the numbers are for the machine
 * that ran them.
 *
 * @author hal.hildebrand
 */
@Tag("performance")
class StandardCullNarrowFrustumTimingTest {

    private static final int[]   ENTITY_COUNTS = { 10_000, 50_000 };
    private static final float[] FOVS          = { 3f, 12f, 40f };
    private static final int     TRIALS        = 7;
    private static final int     CALLS         = 20;
    private static final long    SEED          = 20_261_222L;

    @Test
    void narrowFrustumCullTimes() {
        for (var kind : DsocOcclusionScene.KINDS) {
            for (int n : ENTITY_COUNTS) {
                var scene = new DsocOcclusionScene(kind, n, 4, SEED, DsocOcclusionScene.Profile.SLABS,
                                                   DsocOcclusionScene.Rig.ARC);
                var points = pointsOnly(kind, n);
                for (float fov : FOVS) {
                    var frustum = Frustum3D.createPerspective(scene.eye, scene.target, new Vector3f(0, 1, 0),
                                                              (float) Math.toRadians(fov), 1f, scene.near, scene.far);
                    measure("boxed ", kind, n, fov, scene.index, frustum, scene.eye);
                    measure("points", kind, n, fov, points, frustum, scene.eye);
                }
            }
        }
    }

    private static AbstractSpatialIndex<?, LongEntityID, String> pointsOnly(DsocOcclusionScene.Kind kind, int n) {
        var index = kind.factory().get();
        var random = new Random(SEED);
        float s = kind.scale();
        for (int i = 0; i < n; i++) {
            var p = new Point3f((0.3f + random.nextFloat() * 0.4f) * s, (0.05f + random.nextFloat() * 0.2f) * s,
                                random.nextFloat() * s);
            index.insert(new LongEntityID(i), p, kind.level(), "p" + i);
        }
        return index;
    }

    private static void measure(String population, DsocOcclusionScene.Kind kind, int n, float fov,
                                AbstractSpatialIndex<?, LongEntityID, String> index, Frustum3D frustum, Point3f eye) {
        int returned = 0;
        for (int i = 0; i < 3; i++) { // warm-up
            returned = index.frustumCullVisible(frustum, eye).size();
        }
        var times = new long[TRIALS];
        for (int t = 0; t < TRIALS; t++) {
            long start = System.nanoTime();
            for (int c = 0; c < CALLS; c++) {
                returned = index.frustumCullVisible(frustum, eye).size();
            }
            times[t] = (System.nanoTime() - start) / CALLS;
        }
        Arrays.sort(times);
        System.out.printf("standard cull narrow: %-6s %-6s %6d entities, fov %4.0f: %8.3f ms (min %.3f, max %.3f), returned %d%n",
                          kind.name(), population, n, fov, times[TRIALS / 2] / 1e6, times[0] / 1e6,
                          times[TRIALS - 1] / 1e6, returned);
        assertTrue(returned > 0, kind.name() + " " + population + " fov " + fov + ": the cull returned entities");
    }
}
