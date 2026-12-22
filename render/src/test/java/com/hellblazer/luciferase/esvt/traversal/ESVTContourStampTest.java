/**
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
package com.hellblazer.luciferase.esvt.traversal;

import com.hellblazer.luciferase.esvt.builder.ContourFixtures;
import com.hellblazer.luciferase.esvt.builder.ContourScenes;
import com.hellblazer.luciferase.esvt.builder.ESVTBuilder;
import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.io.ESVTCompressedDeserializer;
import com.hellblazer.luciferase.esvt.io.ESVTCompressedSerializer;
import com.hellblazer.luciferase.esvt.io.ESVTDeserializer;
import com.hellblazer.luciferase.esvt.io.ESVTSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import javax.vecmath.Vector3f;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Contours written before the slab held the surface are not clipped (Luciferase-r8jrw). The builder stamps every leaf
 * it gives a contour (bit 0 of the contour descriptor, the reserved bit); a reader clips a leaf only when it carries
 * the stamp, and otherwise refines the hit as the readers did before the clip: the hit moves to the contour plane
 * when the plane lies inside the leaf's part of the ray, and a leaf is never dropped. A file of cube-root trees
 * written between 2026-12-20 and the clip carries contours whose slab does not hold the surface, and no stamp.
 */
@Timeout(600)
class ESVTContourStampTest {

    @TempDir
    Path dir;

    private static ESVTData mesh(int depth) throws Exception {
        var scene = ContourScenes.sphereMesh(40);
        return new ESVTBuilder().buildFromVoxels(scene.voxels(), depth, scene.grid(), null, scene.triangles());
    }

    @Test
    void theBuilderStampsEveryContouredLeafAndNothingElse() throws Exception {
        var scene = ContourScenes.sphereMesh(40);
        for (var data : new ESVTData[] { mesh(5),
                                         new ESVTBuilder().buildFromVoxels(scene.voxels(), 5, scene.grid()) }) {
            int contoured = 0;
            for (var node : data.nodes()) {
                assertEquals(node.getContourMask() != 0, node.hasContourClip(),
                             "a node is stamped exactly when it has contours");
                if (node.getContourMask() != 0) {
                    contoured++;
                }
            }
            assertTrue(contoured > 100, "the scene has contoured leaves, got " + contoured);
        }
    }

    @Test
    void theStampSurvivesTheFilesAndTheOptimizer() throws Exception {
        var data = mesh(5);
        var plain = dir.resolve("stamp.esvt");
        try (var ser = new ESVTSerializer()) {
            ser.serialize(data, plain);
        }
        var packed = dir.resolve("stamp.esvtz");
        try (var ser = new ESVTCompressedSerializer()) {
            ser.serialize(data, packed);
        }
        ESVTData fromPlain, fromPacked;
        try (var des = new ESVTDeserializer()) {
            fromPlain = des.deserialize(plain);
        }
        try (var des = new ESVTCompressedDeserializer()) {
            fromPacked = des.deserialize(packed);
        }
        var optimized = com.hellblazer.luciferase.esvt.optimization.ESVTLayout.relayout(data,
                com.hellblazer.luciferase.esvt.optimization.ESVTLayout.Order.BREADTH_FIRST, 8);
        var bandwidth = new com.hellblazer.luciferase.esvt.optimization.ESVTBandwidthOptimizer().optimize(data);
        for (var copy : new ESVTData[] { fromPlain, fromPacked, optimized, bandwidth }) {
            int stamped = 0, contoured = 0;
            for (var node : copy.nodes()) {
                contoured += node.getContourMask() != 0 ? 1 : 0;
                stamped += node.hasContourClip() ? 1 : 0;
            }
            assertTrue(contoured > 100);
            assertEquals(contoured, stamped, "every contoured leaf keeps its stamp");
        }
    }

    /** The result of one ray: hit, distance and normal. */
    private record Cast(boolean hit, float t, Vector3f normal) {
    }

    private static Cast cast(ESVTTraversal traversal, ESVTData data, float[] o, Vector3f d) {
        var r = traversal.castRay(new ESVTRay(o[0], o[1], o[2], d.x, d.y, d.z), data.nodes(), data.contours(),
                                  data.farPointers(), 0);
        return new Cast(r.hit, r.t, r.normal == null ? null : new Vector3f(r.normal));
    }

    private static float[][] origins(Vector3f d) {
        var u = Math.abs(d.x) < 0.9 ? new Vector3f(1, 0, 0) : new Vector3f(0, 1, 0);
        var side = new Vector3f();
        side.cross(d, u);
        side.normalize();
        var up = new Vector3f();
        up.cross(d, side);
        int n = 64;
        var out = new float[n * n][];
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) {
                float a = ((i + 0.5f) / n * 2 - 1) * 0.7f, b = ((j + 0.5f) / n * 2 - 1) * 0.7f;
                out[i * n + j] = new float[] { 0.5f - 1.5f * d.x + a * side.x + b * up.x,
                                               0.5f - 1.5f * d.y + a * side.y + b * up.y,
                                               0.5f - 1.5f * d.z + a * side.z + b * up.z };
            }
        }
        return out;
    }

    private static final float[][] DIRECTIONS = { { 0, 0, 1 }, { 1, 0, 0 }, { 1, 1, 1 }, { -0.3f, 0.8f, -0.5f } };

    /**
     * A tree without stamps is read as before the clip: every ray gives what the reader of the earlier commit gave,
     * which {@code setSlabClip(false)} reproduces (the old refine-only code is the {@code !slabClip} branch, checked
     * against {@code ESVTTraversal} at c71f3437); a stamped tree with the same nodes and contours clips and so differs.
     */
    @Test
    void anUnstampedTreeIsNeverClippedAndAStampedTreeIs() throws Exception {
        var stamped = mesh(5);
        var unstamped = ContourFixtures.withoutClipStamp(stamped);
        var clip = new ESVTTraversal();
        var refineOnly = new ESVTTraversal();
        refineOnly.setSlabClip(false);
        int rays = 0, unstampedDiffers = 0, clippedDrops = 0, clippedHitsMore = 0, unstampedHits = 0;
        for (var dir : DIRECTIONS) {
            var d = new Vector3f(dir[0], dir[1], dir[2]);
            d.normalize();
            for (var o : origins(d)) {
                var a = cast(clip, unstamped, o, d);
                var b = cast(refineOnly, stamped, o, d);
                var c = cast(clip, stamped, o, d);
                rays++;
                unstampedHits += a.hit ? 1 : 0;
                if (a.hit != b.hit || (a.hit && (a.t != b.t || !java.util.Objects.equals(a.normal, b.normal)))) {
                    unstampedDiffers++;
                }
                if (a.hit && !c.hit) {
                    clippedDrops++;
                }
                if (!a.hit && c.hit) {
                    clippedHitsMore++;
                }
            }
        }
        assertTrue(unstampedHits > 1_000, "the scene is hit by " + unstampedHits + " of " + rays + " rays");
        assertEquals(0, unstampedDiffers, "an unstamped tree reads as the refine-only reader does, on every ray");
        assertTrue(clippedDrops > 100, "the stamped tree drops hits the unstamped one makes, got " + clippedDrops);
        assertEquals(0, clippedHitsMore, "the clip only removes hits");
    }
}
