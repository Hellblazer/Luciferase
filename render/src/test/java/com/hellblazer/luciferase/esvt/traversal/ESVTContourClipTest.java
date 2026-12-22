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
import com.hellblazer.luciferase.esvt.core.ESVTContour;
import com.hellblazer.luciferase.esvt.core.ESVTData;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Vector3f;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What the clip of the ray against the contour slab does to a picture of a mesh (Luciferase-r8jrw, owner decision
 * 2026-12-22), against the mesh itself: for each scene the tree is built from the mesh and its triangles at the auto
 * depth, parallel rays from six directions are cast through it three ways (no contours; the contour moves the hit
 * but drops no leaf, the reader before the clip; the clip), and each result is compared with the first triangle the
 * ray meets. The hit distance error is measured where reader and mesh both hit, the silhouette error is the number of
 * rays on which they disagree about hitting at all.
 */
@Timeout(600)
class ESVTContourClipTest {

    private static final int RAYS_PER_SIDE = 96;
    private static final double EXTENT = 0.7;

    private static final double[][] DIRECTIONS = { { 0, 0, 1 }, { 1, 0, 0 }, { 0, -1, 0 }, { 1, 1, 1 }, { -0.3, 0.8, -0.5 },
                                                   { 0.2, -0.9, 0.4 } };

    /** What one reader did over every ray of a scene. */
    record Figures(String reader, int rays, int meshHits, int hits, int falsePositives, int falseNegatives,
                   double meanError, double p95Error, double maxError) {
    }

    /** The mesh triangles in the unit cube the readers see, nine doubles each. */
    private static double[] unitTriangles(ContourScenes.Scene scene) {
        var fx = new ContourFixtures(scene.grid());
        var g = scene.triangles();
        var out = new double[g.length];
        for (int i = 0; i < g.length; i++) {
            out[i] = ((double) g[i] * fx.scale() + fx.offset()) / ContourFixtures.COORDINATE_RANGE;
        }
        return out;
    }

    /** The distance along the ray to the nearest triangle, or +infinity; Moller-Trumbore, doubles, no culling. */
    private static double meshT(double[] tri, double[] o, double[] d) {
        double best = Double.POSITIVE_INFINITY;
        for (int t = 0; t < tri.length; t += 9) {
            double e1x = tri[t + 3] - tri[t], e1y = tri[t + 4] - tri[t + 1], e1z = tri[t + 5] - tri[t + 2];
            double e2x = tri[t + 6] - tri[t], e2y = tri[t + 7] - tri[t + 1], e2z = tri[t + 8] - tri[t + 2];
            double px = d[1] * e2z - d[2] * e2y, py = d[2] * e2x - d[0] * e2z, pz = d[0] * e2y - d[1] * e2x;
            double det = e1x * px + e1y * py + e1z * pz;
            if (Math.abs(det) < 1e-14) {
                continue;
            }
            double inv = 1 / det;
            double sx = o[0] - tri[t], sy = o[1] - tri[t + 1], sz = o[2] - tri[t + 2];
            double u = (sx * px + sy * py + sz * pz) * inv;
            if (u < 0 || u > 1) {
                continue;
            }
            double qx = sy * e1z - sz * e1y, qy = sz * e1x - sx * e1z, qz = sx * e1y - sy * e1x;
            double v = (d[0] * qx + d[1] * qy + d[2] * qz) * inv;
            if (v < 0 || u + v > 1) {
                continue;
            }
            double tt = (e2x * qx + e2y * qy + e2z * qz) * inv;
            if (tt > 0 && tt < best) {
                best = tt;
            }
        }
        return best;
    }

    /** Cast every ray of the scene through {@code data} as the reader is set, and compare with the mesh. */
    static Figures measure(String reader, ContourScenes.Scene scene, ESVTData data, boolean contours, boolean clip) {
        return measure(reader, scene, data, contours, clip, 0, 0);
    }

    /**
     * As above with the ray lattice moved by ({@code shiftA}, {@code shiftB}) in the image plane. The lattice is
     * dyadic-friendly: with a zero shift some rays lie exactly in the face plane of a leaf, or through an edge that six
     * leaves share, where which leaf a ray meets is decided by rounding.
     */
    static Figures measure(String reader, ContourScenes.Scene scene, ESVTData data, boolean contours, boolean clip,
                           double shiftA, double shiftB) {
        var tri = unitTriangles(scene);
        var traversal = new ESVTTraversal();
        traversal.setSlabClip(clip);
        double pitch = new ContourFixtures(scene.grid()).spacing();
        int rays = 0, meshHits = 0, hits = 0, fp = 0, fn = 0;
        var errors = new java.util.ArrayList<Double>();
        double sum = 0, max = 0;
        for (var dir : DIRECTIONS) {
            var d = new Vector3f((float) dir[0], (float) dir[1], (float) dir[2]);
            d.normalize();
            var dd = new double[] { d.x, d.y, d.z };
            // an orthonormal basis of the image plane
            var u = Math.abs(d.x) < 0.9 ? new Vector3f(1, 0, 0) : new Vector3f(0, 1, 0);
            var side = new Vector3f();
            side.cross(d, u);
            side.normalize();
            var up = new Vector3f();
            up.cross(d, side);
            for (int i = 0; i < RAYS_PER_SIDE; i++) {
                for (int j = 0; j < RAYS_PER_SIDE; j++) {
                    double a = ((i + 0.5) / RAYS_PER_SIDE * 2 - 1) * EXTENT + shiftA, b = ((j + 0.5) / RAYS_PER_SIDE * 2 - 1) * EXTENT + shiftB;
                    var o = new double[] { 0.5 - 1.5 * dd[0] + a * side.x + b * up.x, 0.5 - 1.5 * dd[1] + a * side.y + b * up.y,
                                           0.5 - 1.5 * dd[2] + a * side.z + b * up.z };
                    double truth = meshT(tri, o, dd);
                    var r = traversal.castRay(new ESVTRay((float) o[0], (float) o[1], (float) o[2], d.x, d.y, d.z),
                                              data.nodes(), contours ? data.contours() : null, data.farPointers(), 0);
                    rays++;
                    boolean meshHit = Double.isFinite(truth);
                    if (meshHit) {
                        meshHits++;
                    }
                    if (r.hit) {
                        hits++;
                    }
                    if (r.hit && !meshHit) {
                        fp++;
                    } else if (!r.hit && meshHit) {
                        fn++;
                    } else if (r.hit) {
                        double e = Math.abs(r.t - truth) / pitch;
                        errors.add(e);
                        sum += e;
                        max = Math.max(max, e);
                    }
                }
            }
        }
        errors.sort(null);
        double p95 = errors.isEmpty() ? 0 : errors.get((int) Math.min(errors.size() - 1, errors.size() * 95L / 100));
        return new Figures(reader, rays, meshHits, hits, fp, fn, errors.isEmpty() ? 0 : sum / errors.size(), p95, max);
    }

    private static void print(String scene, int depth, Figures f) {
        System.out.printf("CLIP %s depth %d, %s: %d rays, mesh hit %d, reader hit %d; false hits %d, missed hits %d; "
                          + "distance error mean %.3f p95 %.3f max %.3f voxels%n", scene, depth, f.reader, f.rays,
                          f.meshHits, f.hits, f.falsePositives, f.falseNegatives, f.meanError, f.p95Error, f.maxError);
    }

    private static int autoDepth(ContourScenes.Scene scene) {
        return new ESVTBuilder().deepestDepthWithinBudget(scene.voxels(), ESVTBuilder.depthForVoxelPitch(scene.grid()),
                                                          scene.grid());
    }

    /** The three readers on one build; returns {plain, refine only, clip}. */
    private static Figures[] threeWays(ContourScenes.Scene scene, boolean withTriangles, int depth) {
        return threeWays(scene, withTriangles, depth, 0, 0);
    }

    private static Figures[] threeWays(ContourScenes.Scene scene, boolean withTriangles, int depth, double shiftA,
                                       double shiftB) {
        var data = new ESVTBuilder().buildFromVoxels(scene.voxels(), depth, scene.grid(), null,
                                                     withTriangles ? scene.triangles() : null);
        assertTrue(data.hasContours());
        var label = scene.name() + (withTriangles ? " from triangles" : " from voxels only");
        var plain = measure("no contours", scene, data, false, true, shiftA, shiftB);
        var refine = measure("contour, no clip", scene, data, true, false, shiftA, shiftB);
        var clip = measure("contour, clipped", scene, data, true, true, shiftA, shiftB);
        for (var f : new Figures[] { plain, refine, clip }) {
            print(label, depth, f);
        }
        return new Figures[] { plain, refine, clip };
    }

    @Test
    void theClipFitsTheSilhouetteAndTheHitToTheMesh() throws Exception {
        int examined = 0;
        for (var scene : new ContourScenes.Scene[] { ContourScenes.sphereMesh(40), ContourScenes.boxesMesh(40),
                                                     ContourScenes.tiltedCubeMesh(40) }) {
            int depth = autoDepth(scene);
            var f = threeWays(scene, true, depth);
            var plain = f[0];
            var refine = f[1];
            var clip = f[2];
            examined += plain.meshHits;
            assertEquals(plain.meshHits, refine.meshHits);
            // the clip drops leaves, so it cannot add false hits to the plain reader's, and the contour that only
            // moves hits cannot change which rays hit
            assertEquals(plain.hits, refine.hits, scene.name() + ": a contour without the clip changes no silhouette");
            assertTrue(clip.falsePositives <= plain.falsePositives, scene.name() + ": the clip adds no false hit");
            // measured on 2026-12-22: false hits fall to 7 percent (sphere), 30 percent (boxes) and 19 percent (tilted
            // cube) of the plain reader's, the mean distance error to 6, 1.6 and 2 percent of it
            assertTrue(clip.falsePositives <= 0.35 * plain.falsePositives,
                       scene.name() + ": the clip removes most false hits: " + clip.falsePositives + " against "
                       + plain.falsePositives);
            assertTrue(clip.meanError <= 0.1 * refine.meanError && clip.meanError <= 0.1 * plain.meanError,
                       scene.name() + ": the clip moves the hit nearer the mesh: " + clip.meanError + " against "
                       + refine.meanError);
            assertEquals(0, clip.falseNegatives, scene.name() + ": the clip opens no hole: no ray the mesh meets misses");
        }
        assertTrue(examined > 10_000, "the scenes must put thousands of rays on the meshes, got " + examined);
    }

    /** The build command's default grid, 256: the sphere shell builds at depth 8 (the leaf budget), 1.25 voxels per leaf. */
    @Test
    void theClipAtTheBuildCommandsDefaultGrid() throws Exception {
        var scene = ContourScenes.sphereMesh(256);
        int depth = autoDepth(scene);
        var f = threeWays(scene, true, depth);
        assertTrue(f[0].meshHits > 10_000);
        assertEquals(0, f[2].falseNegatives, "the clip opens no hole");
        // measured on 2026-12-22: false hits 33 against 459 (7 percent), mean error 0.23 against 2.87 voxels (8 percent)
        assertTrue(f[2].falsePositives <= 0.15 * f[0].falsePositives,
                   "false hits " + f[2].falsePositives + " against " + f[0].falsePositives);
        assertTrue(f[2].meanError <= 0.15 * f[0].meanError, "mean error " + f[2].meanError + " against " + f[0].meanError);
    }

    /**
     * Depth 9, where a leaf is 1/512 of the cube: the float error of a reader's plane test (about 3e-7 of the unit cube
     * for a camera two units away) is a tenth of a percent of the leaf and reaches the slab's padding of 1e-4 of the
     * leaf, so a hit at the slab's edge can be dropped. Every ray the mesh meets must hit.
     *
     * <p>The ray lattice is shifted off the dyadic planes. Unshifted, 9 of the sheet's 698 rays miss: each lies in a
     * face plane of the leaves and meets the sheet exactly on the diagonal edge that six leaves share, where which
     * leaves the ray enters is decided by rounding (the traversal enters the ones the sheet only touches). A known
     * limit of the clip, see the README.
     */
    @Test
    void aDeepTreeClipsNoRayTheMeshMeets() throws Exception {
        var scene = ContourScenes.sheetMesh(40);
        var f = threeWays(scene, true, 9, 0.000613, -0.000377);
        assertTrue(f[0].meshHits > 500, "the sheet must meet at least 500 rays, got " + f[0].meshHits);
        assertEquals(0, f[0].falseNegatives, "the plain tree misses no ray the mesh meets");
        assertEquals(0, f[2].falseNegatives, "the clip drops " + f[2].falseNegatives + " of " + f[0].meshHits
                                             + " rays the mesh meets");
    }

    @Test
    void aVoxelInputGainsLessThanAMeshInput() throws Exception {
        var scene = ContourScenes.sphereMesh(40);
        int depth = autoDepth(scene);
        var voxels = threeWays(scene, false, depth);
        var mesh = threeWays(scene, true, depth);
        // A voxel input has no triangles, so its slab is two voxels thick and the clip changes almost nothing: one of
        // 2160 false hits dropped, mean error 2.148 against 2.150 voxels. A mesh input drops 2014 of them.
        assertTrue(voxels[2].falsePositives >= 0.99 * voxels[0].falsePositives,
                   "a voxel input's clip drops almost no false hit: " + voxels[2].falsePositives + " of "
                   + voxels[0].falsePositives);
        assertTrue(mesh[2].falsePositives <= 0.1 * voxels[2].falsePositives,
                   "triangles cut the false hits to a tenth: " + mesh[2].falsePositives + " against "
                   + voxels[2].falsePositives);
        assertEquals(0, voxels[2].falseNegatives, "the voxel clip opens no hole either");
    }

    @Test
    void aLeafWithAnEmptySlabIsNeverHit() {
        // the producer's marker for a leaf no triangle crosses (ESVTContourProducer.EMPTY_SLAB): a slab 44 to 46
        // normal units along x, past the 31 that any point of the leaf reaches
        int empty = ESVTContour.encodeBounds(ESVTContour.encodeNormal(new Vector3f(1, 0, 0)), 44f, 46f);
        var rand = new Random(7);
        int plainHits = 0, hits = 0;
        for (int morton = 0; morton < 8; morton++) {
            var data = ContourFixtures.leafWithContour(morton, empty);
            var plainData = ContourFixtures.leafWithContour(morton, 0);
            var verts = ContourFixtures.leafVertices(morton);
            var traversal = new ESVTTraversal();
            for (int i = 0; i < 300; i++) {
                float a = rand.nextFloat(), b = rand.nextFloat(), c = rand.nextFloat(), e = rand.nextFloat();
                float sum = a + b + c + e;
                var p = new float[3];
                for (int k = 0; k < 3; k++) {
                    p[k] = (a * verts[k] + b * verts[3 + k] + c * verts[6 + k] + e * verts[9 + k]) / sum;
                }
                var dir = new Vector3f(rand.nextFloat() - 0.5f, rand.nextFloat() - 0.5f, rand.nextFloat() - 0.5f);
                dir.normalize();
                var ray = new ESVTRay(p[0] - 2 * dir.x, p[1] - 2 * dir.y, p[2] - 2 * dir.z, dir.x, dir.y, dir.z);
                if (traversal.castRay(ray.copy(), plainData.nodes(), null, null, 0).hit) {
                    plainHits++;
                }
                if (traversal.castRay(ray.copy(), data.nodes(), data.contours(), null, 0).hit) {
                    hits++;
                }
            }
        }
        assertEquals(2400, plainHits, "every ray through a point of the leaf hits the plain leaf");
        assertEquals(0, hits, "no ray hits a leaf whose slab is empty");
    }
}
