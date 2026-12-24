// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.traversal;

import com.hellblazer.luciferase.esvt.builder.ESVTBuilder;
import com.hellblazer.luciferase.esvt.inspect.SeededScene;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Rays exactly parallel to a leaf's clip slab. Inside the slab such a ray is not cut by it: it meets the clipped leaf
 * where it enters the tetrahedron, on a face, and the slab has no surface on its way. The reader reports that entry with
 * no contour normal. Before the clamp of zero components went, main tilted the ray and reported the slab's centre plane
 * with the slab's normal.
 */
class ESVTContourParallelRayTest {

    @Test
    @DisplayName("a ray inside a clip slab and parallel to it enters the leaf by a face")
    void aRayInsideASlabEntersByAFace() {
        var data = new ESVTBuilder().buildFromVoxels(SeededScene.voxels("spheres", 11, 32, 4), 5, 32);
        var oracle = BruteForceOracle.of(data);
        var rays = ParallelSlabRays.of(oracle);
        int byFace = 0;
        var failures = new ArrayList<String>();
        var traversal = new ESVTTraversal();
        for (int i = 0; i < rays.length / 6; i++) {
            var ray = Arrays.copyOfRange(rays, 6 * i, 6 * i + 6);
            var result = traversal.castRay(new ESVTRay(ray[0], ray[1], ray[2], ray[3], ray[4], ray[5]), data.nodes(),
                                           data.contours(), data.farPointers(), 0);
            double reader = result.hit ? result.t : Double.POSITIVE_INFINITY;
            double exact = oracle.first(ray, 0, 1e-6);
            // a touch of the clipped leaf may be reported or not
            if (Math.abs(reader - exact) > 1e-5 && Math.abs(reader - oracle.first(ray, 0, -1)) > 1e-5) {
                failures.add("ray " + Arrays.toString(ray) + ": exact " + exact + ", reader " + reader);
                continue;
            }
            // the parallel case: no contour normal, and the hit on the face the reader names
            if (result.hit && result.normal == null && result.t > 0) {
                byFace++;
                assertTrue(oracle.leafHolds(ray, result.t, result.nodeIndex, result.childIndex, result.entryFace, 1e-5),
                           "not on face " + result.entryFace + " of the leaf: " + Arrays.toString(ray));
            }
        }
        assertTrue(rays.length / 6 > 500, "too few leaves with a slab along an axis: " + rays.length / 6);
        assertEquals(0, failures.size(), () -> failures.size() + " of " + rays.length / 6 + ", first " + failures.get(0));
        assertTrue(byFace > 100, "too few rays entered a leaf by a face: " + byFace);
    }
}
