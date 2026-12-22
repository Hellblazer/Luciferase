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
    static double[] unitTriangles(ContourScenes.Scene scene) {
        var fx = new ContourFixtures(scene.grid());
        var g = scene.triangles();
        var out = new double[g.length];
        for (int i = 0; i < g.length; i++) {
            out[i] = ((double) g[i] * fx.scale() + fx.offset()) / ContourFixtures.COORDINATE_RANGE;
        }
        return out;
    }

    /** The distance along the ray to the nearest triangle, or +infinity; Moller-Trumbore, doubles, no culling. */
    static double meshT(double[] tri, double[] o, double[] d) {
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
        return measure(reader, scene, data, contours, clip, shiftA, shiftB, 1.5);
    }

    /** As above with every ray starting {@code distance} from the centre of the cube. */
    static Figures measure(String reader, ContourScenes.Scene scene, ESVTData data, boolean contours, boolean clip,
                           double shiftA, double shiftB, double distance) {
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
                    var o = new double[] { 0.5 - distance * dd[0] + a * side.x + b * up.x, 0.5 - distance * dd[1] + a * side.y + b * up.y,
                                           0.5 - distance * dd[2] + a * side.z + b * up.z };
                    // the ray the reader gets has the origin rounded to floats (half an ulp, 3e-5 at a camera 1000 away)
                    double truth = meshT(tri, new double[] { (float) o[0], (float) o[1], (float) o[2] }, dd);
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
     * <p>The lattice is the one of the other scenes, with the image plane on a dyadic grid: 9 of the sheet's 698 rays
     * lie in a face plane of the leaves and meet the sheet exactly on the diagonal edge that six leaves share. The
     * traversal enters the leaves that have that face and not the two the sheet cuts, which only touch the ray at that
     * point, so the leaves it did enter had to hold the contact: a leaf the triangle only touches got the empty slab.
     * The producer now keeps the contact with the closed leaf, a segment or a point as well as a polygon.
     */
    @Test
    void aDeepTreeClipsNoRayTheMeshMeets() throws Exception {
        var scene = ContourScenes.sheetMesh(40);
        var f = threeWays(scene, true, 9);
        assertTrue(f[0].meshHits > 500, "the sheet must meet at least 500 rays, got " + f[0].meshHits);
        assertEquals(0, f[0].falseNegatives, "the plain tree misses no ray the mesh meets");
        assertEquals(0, f[2].falseNegatives, "the clip drops " + f[2].falseNegatives + " of " + f[0].meshHits
                                             + " rays the mesh meets");
    }

    /** The same scene with the lattice moved off the dyadic planes of the leaves. */
    @Test
    void aDeepTreeClipsNoRayOfAShiftedLattice() throws Exception {
        var scene = ContourScenes.sheetMesh(40);
        var f = threeWays(scene, true, 9, 0.000613, -0.000377);
        assertTrue(f[0].meshHits > 500, "the sheet must meet at least 500 rays, got " + f[0].meshHits);
        assertEquals(0, f[0].falseNegatives, "the plain tree misses no ray the mesh meets");
        assertEquals(0, f[2].falseNegatives, "the clip drops " + f[2].falseNegatives + " of " + f[0].meshHits
                                             + " rays the mesh meets");
    }

    /** Rays are {origin xyz, direction xyz}. */
    static void addLines(java.util.List<double[]> rays, int budget, double[] lo, double[] hi, double h,
                                 int family) {
        // family 0: in a face plane of the axis-aligned kind: x lattice, y free, along z (and the two rotations)
        // family 1: in a diagonal face plane: x - y lattice, x free, along z (and rotations)
        // family 2: on a cube edge parallel to an axis: x and y lattice, along z (and rotations)
        // family 3: on a face diagonal of a cube: (x - y, z) lattice, along (1,1,0) (and rotations)
        // family 4: on the main diagonal of a cube: (x - z, y - z) lattice, along (1,1,1)
        var found = new java.util.ArrayList<double[]>();
        for (int rot = 0; rot < (family == 4 ? 1 : 3); rot++) {
            int w = rot, u = (rot + 1) % 3, v = (rot + 2) % 3; // the ray axis and two transverse axes
            double c = Math.sqrt(0.5), c3 = 1 / Math.sqrt(3.0);
            if (family <= 2) {
                int iu0 = (int) Math.ceil(lo[u] / h), iu1 = (int) Math.floor(hi[u] / h);
                int iv0 = (int) Math.ceil(lo[v] / h), iv1 = (int) Math.floor(hi[v] / h);
                int steps = 60;
                for (int a = iu0; a <= iu1; a++) {
                    if (family == 0 || family == 1) {
                        for (int k = 0; k < steps; k++) {
                            double free = lo[v] + (k + 0.37) * (hi[v] - lo[v]) / steps;
                            double uu = family == 0 ? a * h : free; // family 1: u - v = a h
                            double vv = family == 0 ? free : free - a * h;
                            if (family == 1 && (vv < lo[v] - 1 || vv > hi[v] + 1)) {
                                continue;
                            }
                            var o = new double[6];
                            o[w] = -0.25;
                            o[u] = uu;
                            o[v] = vv;
                            o[3 + w] = 1;
                            found.add(o);
                        }
                    } else {
                        for (int b = iv0; b <= iv1; b++) {
                            var o = new double[6];
                            o[w] = -0.25;
                            o[u] = a * h;
                            o[v] = b * h;
                            o[3 + w] = 1;
                            found.add(o);
                        }
                    }
                }
            } else if (family == 3) {
                // along (u + v): lines (u - v = s h, w = k h)
                int s0 = (int) Math.floor((lo[u] - hi[v]) / h), s1 = (int) Math.ceil((hi[u] - lo[v]) / h);
                int k0 = (int) Math.ceil(lo[w] / h), k1 = (int) Math.floor(hi[w] / h);
                for (int sIdx = s0; sIdx <= s1; sIdx++) {
                    for (int k = k0; k <= k1; k++) {
                        var o = new double[6];
                        o[u] = -0.25;
                        o[v] = -0.25 - sIdx * h;
                        o[w] = k * h;
                        o[3 + u] = c;
                        o[3 + v] = c;
                        found.add(o);
                    }
                }
            } else {
                int a0 = (int) Math.floor((lo[0] - hi[2]) / h), a1 = (int) Math.ceil((hi[0] - lo[2]) / h);
                int b0 = (int) Math.floor((lo[1] - hi[2]) / h), b1 = (int) Math.ceil((hi[1] - lo[2]) / h);
                for (int a = a0; a <= a1; a++) {
                    for (int b = b0; b <= b1; b++) {
                        found.add(new double[] { -0.25 + a * h, -0.25 + b * h, -0.25, c3, c3, c3 });
                    }
                }
            }
        }
        // keep at most the budget, evenly
        int stride = Math.max(1, found.size() / budget);
        for (int i = 0; i < found.size(); i += stride) {
            rays.add(found.get(i));
        }
    }

    private static final String[] FAMILIES = { "in a face plane", "in a diagonal face plane", "on a cube edge",
                                               "on a face diagonal", "on the main diagonal" };

    /**
     * Rays built to lie in the face planes of the leaves, along the edges that several leaves share and through their
     * vertices, at depth 6 and 9: every one the mesh meets and the plain reader hits must hit with the clip. These are
     * the rays on which the leaves a ray enters are not the ones that hold the surface (the leaves that only touch the
     * ray's line at the contact point are not entered), so every leaf that holds a point of the surface in its closure
     * needs that point in its slab.
     */
    @Test
    void aRayInAFacePlaneOrAlongASharedEdgeLosesNoHit() throws Exception {
        record Case(ContourScenes.Scene scene, int depth) {
        }
        var cases = new Case[] { new Case(ContourScenes.sheetMesh(40), 9), new Case(ContourScenes.sheetMesh(40), 6),
                                 new Case(ContourScenes.sphereMesh(40), 6), new Case(ContourScenes.boxesMesh(40), 6),
                                 new Case(ContourScenes.tiltedCubeMesh(40), 6),
                                 // the build command's default: grid 256, depth 8
                                 new Case(ContourScenes.sphereMesh(256), 8) };
        int total = 0, totalDropped = 0;
        var failures = new java.util.ArrayList<String>();
        for (var cs : cases) {
            var scene = cs.scene();
            var data = new ESVTBuilder().buildFromVoxels(scene.voxels(), cs.depth(), scene.grid(), null, scene.triangles());
            var tri = unitTriangles(scene);
            var lo = new double[] { 1, 1, 1 };
            var hi = new double[] { 0, 0, 0 };
            for (int i = 0; i < tri.length; i++) {
                lo[i % 3] = Math.min(lo[i % 3], tri[i]);
                hi[i % 3] = Math.max(hi[i % 3], tri[i]);
            }
            double h = 1.0 / (1 << cs.depth());
            var plain = new ESVTTraversal();
            var clip = new ESVTTraversal();
            for (int family = 0; family < FAMILIES.length; family++) {
                var rays = new java.util.ArrayList<double[]>();
                addLines(rays, 12_000, lo, hi, h, family);
                int meshHits = 0, plainMiss = 0, dropped = 0;
                for (var r : rays) {
                    var d = new double[] { (float) r[3], (float) r[4], (float) r[5] };
                    var ray = new ESVTRay((float) r[0], (float) r[1], (float) r[2], (float) r[3], (float) r[4], (float) r[5]);
                    double truth = meshT(tri, new double[] { (float) r[0], (float) r[1], (float) r[2] }, d);
                    if (!Double.isFinite(truth)) {
                        continue;
                    }
                    meshHits++;
                    var rp = plain.castRay(ray, data.nodes(), null, data.farPointers(), 0);
                    var rc = clip.castRay(new ESVTRay((float) r[0], (float) r[1], (float) r[2], (float) r[3], (float) r[4],
                                                      (float) r[5]), data.nodes(), data.contours(), data.farPointers(), 0);
                    if (!rp.hit) {
                        plainMiss++;
                    } else if (!rc.hit) {
                        dropped++;
                    }
                }
                System.out.printf("LATTICE %s depth %d, rays %s: %d cast, mesh hit %d, plain misses %d, clip drops %d%n",
                                  scene.name(), cs.depth(), FAMILIES[family], rays.size(), meshHits, plainMiss, dropped);
                total += meshHits;
                totalDropped += dropped;
                if (plainMiss > 0) {
                    failures.add(scene.name() + " depth " + cs.depth() + ", rays " + FAMILIES[family] + ": the plain reader misses "
                                 + plainMiss + " of " + meshHits + " rays the mesh meets");
                }
                if (dropped > 0) {
                    failures.add(scene.name() + " depth " + cs.depth() + ", rays " + FAMILIES[family] + ": the clip drops "
                                 + dropped + " of " + meshHits + " rays the mesh meets");
                }
            }
        }
        assertTrue(total > 20_000, "the lattice rays must put thousands of hits on the meshes, got " + total);
        assertTrue(failures.isEmpty(), String.join("; ", failures));
    }

    /**
     * A camera far from the cube. The reader works from the point where the ray enters the unit cube, not from the
     * camera: the ray is moved to 0.25 before its entry once the entry is more than 2 away, so every position and
     * distance inside the tree is of the size of the cube whatever the camera distance (before, the float error of a
     * position grew with the distance: at 100 the ray-triangle test lost leaves the ray crosses near an edge, and the
     * slab, 0.002 voxel thick on the depth-9 sheet, is thinner than the float error of {@code t} there, so the clip
     * dropped 3 of 3,504 rays the mesh meets). Over five lattice shifts at camera distances of 3, 10, 30, 100 and 1000
     * from the centre of the cube, no ray the mesh meets is missed by the plain reader or dropped by the clip, and the
     * distance error against the mesh stays at the near camera's.
     */
    @Test
    void aFarCameraLosesNoHit() throws Exception {
        var scene = ContourScenes.sheetMesh(40);
        var data = new ESVTBuilder().buildFromVoxels(scene.voxels(), 9, scene.grid(), null, scene.triangles());
        var failures = new java.util.ArrayList<String>();
        int total = 0;
        double nearMax = 0;
        for (double distance : new double[] { 3, 10, 30, 100, 1000 }) {
            int hits = 0, dropped = 0, plainMissed = 0;
            double maxError = 0;
            for (double shift : new double[] { 0, 0.000613, -0.000377, 0.00171, 0.0123 }) {
                var plain = measure("no contours", scene, data, false, true, shift, -shift / 2, distance);
                var clip = measure("contour, clipped", scene, data, true, true, shift, -shift / 2, distance);
                print(scene.name() + " camera at " + distance + " shift " + shift, 9, clip);
                hits += clip.meshHits();
                plainMissed += plain.falseNegatives();
                dropped += clip.falseNegatives() - plain.falseNegatives();
                maxError = Math.max(maxError, clip.maxError());
            }
            total += hits;
            System.out.printf("FARCAMERA distance %.0f: %d mesh hits, plain reader misses %d, the clip drops %d, max distance error %.4f voxels%n",
                              distance, hits, plainMissed, dropped, maxError);
            if (distance == 3) {
                nearMax = maxError;
            }
            if (dropped > 0 || plainMissed > 0) {
                failures.add("camera at " + distance + ": the plain reader misses " + plainMissed + " and the clip drops "
                             + dropped + " of " + hits + " rays the mesh meets");
            }
            // the reported distance is a float near the camera distance: 4 ulp of it, and the rounding of the camera to
            // floats (a lateral shift of half an ulp), against a voxel of 0.02 of the cube
            double allowed = nearMax + (4 * Math.ulp((float) distance) + Math.ulp((float) distance)) / 0.02 * 3;
            if (maxError > allowed) {
                failures.add("camera at " + distance + ": distance error " + maxError + " voxels, over " + allowed);
            }
        }
        assertTrue(total > 15_000, "the views meet the sheet " + total + " times");
        assertTrue(failures.isEmpty(), String.join("; ", failures));
    }

    /**
     * A camera inside the cube, and rays that start inside a leaf, are not moved (the entry is 0): the figures are the
     * mesh's, with no ray missed or dropped.
     */
    @Test
    void aCameraInsideTheCubeLosesNoHit() throws Exception {
        var scene = ContourScenes.sheetMesh(40);
        var data = new ESVTBuilder().buildFromVoxels(scene.voxels(), 9, scene.grid(), null, scene.triangles());
        for (double distance : new double[] { 0.1, 0.3, 0.6 }) {
            var plain = measure("no contours", scene, data, false, true, 0, 0, distance);
            var clip = measure("contour, clipped", scene, data, true, true, 0, 0, distance);
            print(scene.name() + " camera at " + distance, 9, clip);
            assertTrue(clip.meshHits() > 100, "the view meets the sheet");
            assertEquals(0, plain.falseNegatives(), "plain misses at " + distance);
            assertEquals(0, clip.falseNegatives(), "clip drops at " + distance);
        }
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
