// SPDX-License-Identifier: AGPL-3.0-only
package com.hellblazer.luciferase.portal.web.service;

import com.hellblazer.luciferase.esvt.traversal.ESVTRay;
import com.hellblazer.luciferase.esvt.traversal.ESVTTraversal;
import com.hellblazer.luciferase.lucien.entity.UUIDEntityID;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.portal.web.dto.CreateRenderRequest;
import com.hellblazer.luciferase.portal.web.dto.CreateRenderRequest.RenderType;
import com.hellblazer.luciferase.portal.web.dto.RaycastRequest;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code RenderService.raycast} on an ESVT render passes the root index 0 and the tree's contours and far pointers to
 * {@link ESVTTraversal#castRay(ESVTRay, com.hellblazer.luciferase.esvt.core.ESVTNodeUnified[], int[], int[], int)}
 * (Luciferase-r8jrw). It once passed the root type where the root index belongs, and no contours or far pointers.
 */
class RenderServiceEsvtRaycastTest {

    private static final String SESSION = "esvt-raycast";
    private static final int GRID = 64;
    /**
     * Depth 5 on a grid of 64 makes a leaf two voxels across. A voxel-built slab is two voxels thick and a leaf keeps
     * it only where it is narrower than the leaf, so at depth 5 on a grid of 32 (a leaf of one voxel) 6 of 6,798 leaves
     * had a contour and the contours moved no ray; here 885 of 6,792 do and they move 129 of 397 hits.
     */
    private static final int DEPTH = 5;

    /** A solid ball of entities at lattice points (radius 0.22 around the centre). */
    private static Tetree<UUIDEntityID, Object> ball() {
        var tetree = new Tetree<UUIDEntityID, Object>(UUIDEntityID::new, 10, (byte) 10);
        for (int x = 0; x < GRID; x++) {
            for (int y = 0; y < GRID; y++) {
                for (int z = 0; z < GRID; z++) {
                    float px = (x + 0.5f) / GRID, py = (y + 0.5f) / GRID, pz = (z + 0.5f) / GRID;
                    float dx = px - 0.5f, dy = py - 0.5f, dz = pz - 0.5f;
                    if (dx * dx + dy * dy + dz * dz <= 0.22f * 0.22f) {
                        tetree.insert(new Point3f(px, py, pz), (byte) 10, Map.of());
                    }
                }
            }
        }
        return tetree;
    }

    @Test
    void theServiceCastsFromNodeZeroWithTheTreesContoursAndFarPointers() {
        var service = new RenderService();
        service.createRender(SESSION, ball(), new CreateRenderRequest(RenderType.ESVT, DEPTH, GRID));
        var data = service.getESVTData(SESSION);
        assertNotNull(data);
        assertEquals(6, data.rootType(), "a voxel-built tree has a cube root");
        assertTrue(data.hasContours(), "the default builder writes contours, which the web renderer now applies");
        // non-vacuity: a tree whose leaves hold stamped contours (hasContours is true for a handful of leaves)
        int stamped = 0;
        for (var node : data.nodes()) {
            if (node != null && node.hasContour() && node.hasContourClip()) {
                stamped++;
            }
        }
        assertTrue(stamped > 100, "the tree has leaves with stamped contours, as the clip needs: " + stamped);

        var tr = new ESVTTraversal();
        // The service normalizes the direction, in float, before it casts
        float dx = 0.01f, dy = 0.02f, dz = 1f;
        float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        int hits = 0, contoured = 0;
        // Rays along +z through a grid of points across the ball, from in front of the cube
        for (int i = 0; i < 24; i++) {
            for (int j = 0; j < 24; j++) {
                float ox = 0.3f + 0.4f * (i + 0.37f) / 24, oy = 0.3f + 0.4f * (j + 0.61f) / 24;
                var served = service.raycast(SESSION, new RaycastRequest(ox, oy, -1f, dx, dy, dz, null));
                var ray = new ESVTRay(ox, oy, -1f, dx / len, dy / len, dz / len);
                var direct = tr.castRay(ray, data.nodes(), data.contours(), data.farPointers(), 0);
                var plain = tr.castRay(ray, data.nodes(), null, data.farPointers(), 0);
                assertEquals(direct.hit, served.hit(), "ray " + i + "," + j);
                if (direct.hit) {
                    hits++;
                    assertEquals(direct.t, served.distance(), 1e-6f, "ray " + i + "," + j);
                    if (Math.abs(direct.t - plain.t) > 1e-6f) {
                        contoured++;
                    }
                }
            }
        }
        assertTrue(hits > 200, "the rays reach the ball: " + hits);
        assertTrue(contoured > 20, "contours move the hit on many rays, so a call without them differs: " + contoured);
    }
}
