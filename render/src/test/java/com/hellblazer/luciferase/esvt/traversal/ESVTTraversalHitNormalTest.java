// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.traversal;

import com.hellblazer.luciferase.esvt.builder.ESVTBuilder;
import com.hellblazer.luciferase.esvt.core.ESVTContour;
import com.hellblazer.luciferase.esvt.inspect.InspectionRays;
import com.hellblazer.luciferase.esvt.inspect.SeededScene;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** A hit's normal is a contour normal of the leaf that was hit, or there is none. */
class ESVTTraversalHitNormalTest {

    /**
     * Along a face that leaves share, a leaf with a contour can be met first and a nearer leaf without one after it.
     * The nearer hit must not keep the farther leaf's normal.
     */
    @Test
    void aNearerHitWithoutAContourDoesNotKeepTheFartherLeafsNormal() {
        var data = new ESVTBuilder().buildFromVoxels(SeededScene.voxels("spheres", 11, 32, 4), 5, 32);
        var rays = InspectionRays.grazing(1, 50_000);
        var traversal = new ESVTTraversal();
        int withNormal = 0;
        for (int at = 0; at < rays.length; at += 6) {
            var hit = traversal.castRay(new ESVTRay(rays[at], rays[at + 1], rays[at + 2], rays[at + 3], rays[at + 4],
                                                    rays[at + 5]), data.nodes(), data.contours(), null, 0);
            if (!hit.hit || hit.normal == null) {
                continue;
            }
            withNormal++;
            var leaf = data.nodes()[data.nodes()[hit.nodeIndex].getChildIndex(hit.childIndex, hit.nodeIndex,
                                                                              data.farPointers())];
            boolean own = false;
            for (int face = 0, stored = 0; face < 4; face++) {
                if ((leaf.getContourMask() & 1 << face) != 0) {
                    var normal = ESVTContour.decodeNormal(data.contours()[leaf.getContourPtr() + stored++]);
                    normal.normalize();
                    own |= Math.abs(Math.abs(normal.dot(hit.normal)) - 1f) < 1e-5f;
                }
            }
            assertTrue(own, "ray " + at / 6 + ": the normal " + hit.normal + " is not the hit leaf's");
        }
        assertTrue(withNormal > 500, "too few hits with a normal to say anything: " + withNormal);
    }
}
