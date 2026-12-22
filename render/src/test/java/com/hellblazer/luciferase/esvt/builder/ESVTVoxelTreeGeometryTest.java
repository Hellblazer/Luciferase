/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the 3D Incremental Voronoi system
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
 * <https://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.esvt.builder;

import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.core.ESVTNodeUnified;
import com.hellblazer.luciferase.esvt.traversal.ESVTChildGeometry;
import com.hellblazer.luciferase.esvt.traversal.ESVTRay;
import com.hellblazer.luciferase.esvt.traversal.ESVTTraversal;
import com.hellblazer.luciferase.geometry.Point3i;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A tree built from voxels is drawn over the whole cube, as the tetrahedra that meet its voxel boxes
 * (Luciferase-r8jrw).
 *
 * <p>Voxel {@code i} is the box from its mapped point to the mapped point of {@code i + 1}; every tetrahedron of the
 * target level whose interior meets a box is a leaf. Before the fix the builder put each voxel's low-corner point in
 * the one leaf it fell in, and leaves smaller than a voxel left holes between the points.
 *
 * <ul>
 *   <li>{@link #theLeavesAreTheTetrahedraThatMeetAVoxelAndEveryVoxelCentreIsInOne}: the leaves are exactly the tetrahedra that lucien's own
 *       geometry says meet a voxel, every voxel centre lies in a drawn leaf, and the voxel recorded for a leaf meets it.</li>
 *   <li>{@link #theBuilderReportsNoLeafDrawnElsewhere}: the build log's count of moved leaves is 0.</li>
 *   <li>{@link #aSphereIsDrawnAsASphereFromEveryDirection}: CPU rays against the analytic sphere.</li>
 *   <li>{@link #contoursPutTheHitsCloserToTheSphere}: the contoured sphere against the plain one.</li>
 * </ul>
 *
 * <p>Seeded, no clocks. The figures each test prints are the ones quoted in the PR.
 *
 * @author hal.hildebrand
 */
class ESVTVoxelTreeGeometryTest {

    private static final int GRID = 64;
    private static final int DEPTH = 5;

    /** A leaf's reach in the unit cube: one cell edge at depth 5. */
    private static final float LEAF = 1.0f / (1 << DEPTH);

    // ---- scenes: the same two the PR figures quote ----

    private static List<Point3i> sphereScene() {
        return ContourFixtures.sphere(32, 32, 32, 14f);
    }

    private static List<Point3i> blockScene() {
        return ContourFixtures.block(16, 48, 16, 48, 12, 30);
    }

    /** A sphere away from the cube diagonal, so most of it lies outside the type-0 simplex. */
    private static List<Point3i> offCentreSphereScene() {
        return ContourFixtures.sphere(14, 46, 20, 9f);
    }

    // ---- the readers' reconstruction of the tree ----

    private static ContourFixtures.Drawn reconstruct(ESVTData data) {
        return ContourFixtures.reconstruct(data);
    }

    /** True when {@code p} is inside (or on the boundary of) the tetrahedron {@code v}, by barycentric coordinates. */
    private static boolean inside(float[] v, float[] p) {
        double[] a = { v[3] - v[0], v[4] - v[1], v[5] - v[2] };
        double[] b = { v[6] - v[0], v[7] - v[1], v[8] - v[2] };
        double[] c = { v[9] - v[0], v[10] - v[1], v[11] - v[2] };
        double[] d = { p[0] - v[0], p[1] - v[1], p[2] - v[2] };
        double det = det(a, b, c);
        if (det == 0.0) {
            return false;
        }
        double l1 = det(d, b, c) / det, l2 = det(a, d, c) / det, l3 = det(a, b, d) / det;
        double l0 = 1.0 - l1 - l2 - l3;
        double slack = -1e-3; // float rounding of the vertex arithmetic, far below a voxel
        return l0 >= slack && l1 >= slack && l2 >= slack && l3 >= slack;
    }

    private static double det(double[] a, double[] b, double[] c) {
        return a[0] * (b[1] * c[2] - b[2] * c[1]) - a[1] * (b[0] * c[2] - b[2] * c[0])
               + a[2] * (b[0] * c[1] - b[1] * c[0]);
    }

    private void assertVoxelsInTheirLeaves(String scene, List<Point3i> voxels) {
        var builder = new ESVTBuilder(ESVTBuilder.NO_CONTOURS);
        var data = builder.buildFromVoxels(voxels, DEPTH, GRID);
        var frame = ESVTBuilder.voxelFrame(voxels, GRID);
        var drawn = reconstruct(data);

        // The leaves of the tree are the tetrahedra that meet a voxel box, counted here from lucien's own tetrahedra
        // and not from the builder's Bey subdivision
        var fx = new ContourFixtures(GRID);
        var expected = fx.leavesMeeting(voxels, DEPTH);
        assertEquals(expected.size(), data.leafCount(), scene + ": one leaf per tetrahedron that meets a voxel");
        assertEquals(expected.size(), drawn.leafNodes().size(), scene + ": the reader reaches every leaf");
        var drawnKeys = new java.util.HashSet<String>();
        for (int leaf : drawn.leafNodes()) {
            drawnKeys.add(ContourFixtures.key(ContourFixtures.tetOfDrawn(drawn.verts()[leaf], drawn.types()[leaf])));
        }
        assertEquals(expected.keySet(), drawnKeys, scene + ": the drawn leaves are those tetrahedra");

        // Every voxel centre is inside at least one drawn leaf: look in the drawn leaves of its cell
        var byCell = new java.util.HashMap<String, List<Integer>>();
        for (int leaf : drawn.leafNodes()) {
            var t = ContourFixtures.tetOfDrawn(drawn.verts()[leaf], drawn.types()[leaf]);
            byCell.computeIfAbsent(t.x + "," + t.y + "," + t.z, k -> new ArrayList<>()).add(leaf);
        }
        float cell = 1.0f / (1 << DEPTH);
        int notInside = 0;
        for (var voxel : voxels) {
            var p = frame.toUnitCube(voxel);
            p[0] += fx.spacing() / 2;
            p[1] += fx.spacing() / 2;
            p[2] += fx.spacing() / 2;
            var key = (int) Math.floor(p[0] / cell) * (1 << (21 - DEPTH)) + "," + (int) Math.floor(p[1] / cell)
                      * (1 << (21 - DEPTH)) + "," + (int) Math.floor(p[2] / cell) * (1 << (21 - DEPTH));
            boolean found = false;
            for (int leaf : byCell.getOrDefault(key, List.of())) {
                if (inside(drawn.verts()[leaf], p)) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                notInside++;
            }
        }
        assertEquals(0, notInside, scene + ": voxel centres outside every drawn leaf");

        // The voxel the builder records for leaf k meets the tetrahedron drawn for the k-th leaf node
        int wrongLeaf = 0;
        for (int k = 0; k < drawn.leafNodes().size(); k++) {
            var voxel = new Point3i(data.getLeafVoxelX(k), data.getLeafVoxelY(k), data.getLeafVoxelZ(k));
            var v = drawn.verts()[drawn.leafNodes().get(k)];
            var tet = new double[12];
            for (int i = 0; i < 12; i++) {
                tet[i] = (double) v[i] * ContourFixtures.COORDINATE_RANGE;
            }
            double[] lo = {voxel.x * frame.scale() + frame.offsetX(), voxel.y * frame.scale() + frame.offsetY(),
                           voxel.z * frame.scale() + frame.offsetZ()};
            if (!ESVTVoxelOverlap.overlaps(tet, lo[0], lo[1], lo[2], lo[0] + frame.scale(), lo[1] + frame.scale(),
                                           lo[2] + frame.scale())) {
                wrongLeaf++;
            }
        }
        assertEquals(0, wrongLeaf, scene + ": recorded voxels that do not meet the leaf that records them");
        System.out.printf("DRAWN %s: %d voxels, %d leaves, %d nodes, every voxel centre inside a leaf%n", scene,
                          voxels.size(), data.leafCount(), data.nodeCount());
    }

    @Test
    void theLeavesAreTheTetrahedraThatMeetAVoxelAndEveryVoxelCentreIsInOne() {
        assertVoxelsInTheirLeaves("sphere", sphereScene());
        assertVoxelsInTheirLeaves("block", blockScene());
        assertVoxelsInTheirLeaves("off-centre sphere", offCentreSphereScene());
    }

    @Test
    void theBuilderReportsNoLeafDrawnElsewhere() {
        for (var scene : List.of(sphereScene(), blockScene(), offCentreSphereScene())) {
            for (float contourError : new float[] { ESVTBuilder.NO_CONTOURS, ESVTBuilder.DEFAULT_CONTOUR_ERROR }) {
                var builder = new ESVTBuilder(contourError);
                var data = builder.buildFromVoxels(scene, DEPTH, GRID);
                assertEquals(0, builder.leavesDrawnElsewhere(),
                             "leaves drawn as another tetrahedron (before the fix: 916 of 956 for the sphere)");
                assertTrue(data.leafCount() > 0);
            }
        }
    }

    @Test
    void leavesOfAllSixTypesReachTheTreeAndTheSphereFillsAllSixRoots() {
        var data = new ESVTBuilder(ESVTBuilder.NO_CONTOURS).buildFromVoxels(sphereScene(), DEPTH, GRID);
        assertEquals(0x3F, data.root().getChildMask(), "a sphere on the cube diagonal has voxels in all six roots");
        var drawn = reconstruct(data);
        var seen = new boolean[6];
        for (int leaf : drawn.leafNodes()) {
            seen[drawn.types()[leaf]] = true;
        }
        for (int t = 0; t < 6; t++) {
            assertTrue(seen[t], "no leaf of type " + t);
        }
    }

    // ---- rays against the analytic sphere ----

    /** Orthographic rays, a grid of {@code n x n} across a disc of radius {@code reach}, aimed along {@code dir}. */
    private record Camera(float dx, float dy, float dz) {

        float[] unit() {
            float n = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
            return new float[] { dx / n, dy / n, dz / n };
        }
    }

    private static final Camera[] CAMERAS = { new Camera(0, 0, 1), new Camera(1, 0, 0), new Camera(1, 1, 1),
                                              new Camera(-0.3f, 0.8f, -0.5f), new Camera(0.2f, -0.9f, 0.4f) };

    private static final int RAYS_ACROSS = 48;

    /** Hits of the 32 x 32 grid at the type-0 single-root leaf of anOldSingleRootTreeStillReadsAsBefore. */
    private static final int LEGACY_HITS = 136;

    /** Results of one pass of rays at one sphere with one tree. */
    private record Pass(int rays, int analyticHits, int innerRequired, int outerAllowed, int hits, int missedInner,
                        int hitOutside, double meanSurfaceDistance, double maxSurfaceDistance, int measured,
                        double[] distances) {}

    /**
     * Cast the camera's rays at the solid ball of {@code radius} (in voxel centres) around {@code centre} (unit
     * cube). The voxels are the boxes whose centres lie within {@code radius} of the centre, so the union of the boxes
     * contains the ball of radius {@code radius - h} and lies inside the ball of radius {@code radius + h}, where
     * {@code h = sqrt(3) / 2} voxels is the half-diagonal of a box; the leaves add at most one leaf diagonal
     * ({@code sqrt(3) * leaf}) outside. Stated tolerance: a ray within {@code radius - h} of the centre must hit; a ray
     * beyond {@code radius + h + sqrt(3) * leaf} must miss; the hit count lies between the two analytic silhouettes.
     * Each hit point's distance from the sphere is measured.
     */
    private static Pass cast(ESVTData data, boolean useContours, float[] centre, float radius, float spacing,
                             Camera camera) {
        var tr = new ESVTTraversal();
        float[] d = camera.unit();
        float[] up = Math.abs(d[2]) < 0.9f ? new float[] { 0, 0, 1 } : new float[] { 1, 0, 0 };
        float ux = d[1] * up[2] - d[2] * up[1], uy = d[2] * up[0] - d[0] * up[2], uz = d[0] * up[1] - d[1] * up[0];
        float un = (float) Math.sqrt(ux * ux + uy * uy + uz * uz);
        ux /= un;
        uy /= un;
        uz /= un;
        float vx = d[1] * uz - d[2] * uy, vy = d[2] * ux - d[0] * uz, vz = d[0] * uy - d[1] * ux;
        float halfDiagonal = 0.8660254f * spacing;
        float inner = radius - halfDiagonal, outer = radius + halfDiagonal + 1.7320508f * LEAF;
        float reach = outer + LEAF;
        int analytic = 0, innerCount = 0, outerCount = 0, hits = 0, missedInner = 0, hitOutside = 0, measured = 0;
        double sum = 0, max = 0;
        var distances = new double[RAYS_ACROSS * RAYS_ACROSS];
        java.util.Arrays.fill(distances, Double.NaN);
        for (int i = 0; i < RAYS_ACROSS; i++) {
            for (int j = 0; j < RAYS_ACROSS; j++) {
                float s = ((i + 0.5f) / RAYS_ACROSS * 2 - 1) * reach, t = ((j + 0.5f) / RAYS_ACROSS * 2 - 1) * reach;
                float ox = centre[0] + s * ux + t * vx - 2 * d[0];
                float oy = centre[1] + s * uy + t * vy - 2 * d[1];
                float oz = centre[2] + s * uz + t * vz - 2 * d[2];
                // distance from the centre to the ray's line
                float px = ox - centre[0], py = oy - centre[1], pz = oz - centre[2];
                float along = px * d[0] + py * d[1] + pz * d[2];
                float perp = (float) Math.sqrt(Math.max(0, px * px + py * py + pz * pz - along * along));
                if (perp <= radius) {
                    analytic++;
                }
                if (perp <= inner) {
                    innerCount++;
                }
                if (perp <= outer) {
                    outerCount++;
                }
                boolean mustHit = perp <= inner;
                boolean mayHit = perp <= outer;
                var r = tr.castRay(new ESVTRay(ox, oy, oz, d[0], d[1], d[2]), data.nodes(),
                                   useContours ? data.contours() : null, data.farPointers(), 0);
                if (r.hit) {
                    hits++;
                    if (!mayHit) {
                        hitOutside++;
                    }
                    float hx = r.x - centre[0], hy = r.y - centre[1], hz = r.z - centre[2];
                    double dist = Math.abs(Math.sqrt(hx * hx + hy * hy + hz * hz) - radius);
                    sum += dist;
                    distances[i * RAYS_ACROSS + j] = dist;
                    max = Math.max(max, dist);
                    measured++;
                } else if (mustHit) {
                    missedInner++;
                }
            }
        }
        return new Pass(RAYS_ACROSS * RAYS_ACROSS, analytic, innerCount, outerCount, hits, missedInner, hitOutside,
                        measured == 0 ? 0 : sum / measured, max, measured, distances);
    }

    /**
     * {@code observedMaxHits} is the most hits any of the five cameras gave when this was written (the run is
     * deterministic); a count more than 5 percent above it fails, which is much tighter than the analytic bracket and
     * catches a tree whose leaves have moved or grown.
     */
    private void assertSphereDrawn(String scene, List<Point3i> voxels, Point3i voxelCentre, float voxelRadius,
                                   int observedMaxHits) {
        var builder = new ESVTBuilder(ESVTBuilder.NO_CONTOURS);
        var data = builder.buildFromVoxels(voxels, DEPTH, GRID);
        var frame = ESVTBuilder.voxelFrame(voxels, GRID);
        float spacing = frame.scale() / ContourFixtures.COORDINATE_RANGE;
        float[] centre = frame.toUnitCube(voxelCentre);
        for (int a = 0; a < 3; a++) {
            centre[a] += spacing / 2; // the centre of the voxel's box
        }
        float radius = voxelRadius * spacing;
        float bound = 0.8660254f * spacing + 1.7320508f * LEAF;
        for (var camera : CAMERAS) {
            var pass = cast(data, false, centre, radius, spacing, camera);
            System.out.printf("SPHERE %s dir=(%.1f,%.1f,%.1f): analytic %d hits, bracket %d..%d, drawn %d; "
                              + "hit-to-surface mean %.4f max %.4f (leaf %.4f)%n", scene, camera.dx, camera.dy,
                              camera.dz, pass.analyticHits, pass.innerRequired, pass.outerAllowed, pass.hits,
                              pass.meanSurfaceDistance, pass.maxSurfaceDistance, LEAF);
            assertEquals(0, pass.missedInner, scene + " " + camera + ": rays through the solid core that miss");
            assertEquals(0, pass.hitOutside, scene + " " + camera + ": hits beyond the leaves of the voxel boxes");
            assertTrue(pass.hits >= pass.innerRequired && pass.hits <= pass.outerAllowed,
                       scene + " " + camera + ": " + pass.hits + " hits, the analytic silhouette allows "
                       + pass.innerRequired + ".." + pass.outerAllowed);
            assertTrue(pass.hits <= 1.05 * observedMaxHits,
                       scene + " " + camera + ": " + pass.hits + " hits, more than 5% above the " + observedMaxHits
                       + " seen when this was written");
            assertTrue(pass.maxSurfaceDistance <= bound,
                       scene + " " + camera + ": a hit " + pass.maxSurfaceDistance + " from the surface, bound " + bound);
        }
    }

    @Test
    void aSphereIsDrawnAsASphereFromEveryDirection() {
        assertSphereDrawn("sphere", sphereScene(), new Point3i(32, 32, 32), 14f, 1045);
        assertSphereDrawn("off-centre sphere", offCentreSphereScene(), new Point3i(14, 46, 20), 9f, 848);
    }

    @Test
    void contoursPutTheHitsCloserToTheSphere() {
        var voxels = sphereScene();
        var plainData = new ESVTBuilder(ESVTBuilder.NO_CONTOURS).buildFromVoxels(voxels, DEPTH, GRID);
        var contouredData = new ESVTBuilder().buildFromVoxels(voxels, DEPTH, GRID);
        assertTrue(contouredData.hasContours(), "the scene carries contours");
        assertEquals(plainData.nodeCount(), contouredData.nodeCount(), "contours change no node");
        var frame = ESVTBuilder.voxelFrame(voxels, GRID);
        float spacing = frame.scale() / ContourFixtures.COORDINATE_RANGE;
        float[] centre = frame.toUnitCube(new Point3i(32, 32, 32));
        for (int a = 0; a < 3; a++) {
            centre[a] += spacing / 2;
        }
        float radius = 14f * spacing;

        // The same rays in both passes: the means below are over the rays that hit with and without the contour
        // (a mean over each pass's own hits would move when the clip drops the farthest hits, with no ray moving)
        double plainSum = 0, contouredSum = 0;
        int sameRays = 0, plainHits = 0, contouredHits = 0, contouredMissedInner = 0, nearer = 0, farther = 0;
        for (var camera : CAMERAS) {
            var plain = cast(plainData, false, centre, radius, spacing, camera);
            var contoured = cast(contouredData, true, centre, radius, spacing, camera);
            for (int k = 0; k < plain.distances.length; k++) {
                double a = plain.distances[k], b = contoured.distances[k];
                if (!Double.isNaN(a) && !Double.isNaN(b)) {
                    plainSum += a;
                    contouredSum += b;
                    sameRays++;
                    if (b < a) {
                        nearer++;
                    } else if (b > a) {
                        farther++;
                    }
                }
            }
            plainHits += plain.hits;
            contouredHits += contoured.hits;
            contouredMissedInner += contoured.missedInner;
            // The readers clip the ray to the slab (2026-12-22): a contour adds no hit, and drops those whose leaf the
            // slab misses
            assertTrue(contoured.hits <= plain.hits, "a contour never adds a hit");
        }
        assertEquals(0, contouredMissedInner, "the clip drops no ray through the solid core");
        double plainMean = plainSum / sameRays, contouredMean = contouredSum / sameRays;
        System.out.printf("CONTOURS: %d rays hit with and without the contour (plain %d hits, contoured %d); mean distance "
                          + "of the hit to the analytic sphere over those rays: plain %.5f, contoured %.5f (%.2f%% closer); "
                          + "nearer on %d, farther on %d; leaf %.4f%n", sameRays, plainHits, contouredHits, plainMean,
                          contouredMean, 100.0 * (1 - contouredMean / plainMean), nearer, farther, LEAF);
        // 4,752 plain hits and 4,633 clipped ones over the five cameras when this was written (2026-12-22): a voxel
        // input's slab is two voxels thick, and the clip drops 2.5 percent of the hits; more than 5 percent would be a
        // slab that misses the surface
        assertTrue(contouredHits >= 0.95 * plainHits, "the clip dropped " + (plainHits - contouredHits) + " of "
                                                      + plainHits + " hits");
        // Over the 4,633 rays that hit in both passes the mean distance to the sphere fell from 0.02019 to 0.01592,
        // 21.1 percent closer (nearer on 1,958 rays, farther on 12); an earlier version of this test compared the
        // mean of each pass's own hits and read 1.8 percent, because the clip drops the farthest hits. The bound is
        // 15 percent, 6 points under the measurement, so that a contour that helps by a few percent fails
        assertTrue(contouredMean <= 0.85 * plainMean, "contoured " + contouredMean + " is not at least 15% closer than plain "
                                                        + plainMean);
    }

    @Test
    void theTypeIsPartOfTheKeyOfANode() {
        // Two voxels in one cell and in different tetrahedra of it give two leaves, not one: a cell holds six types
        var fx = new ContourFixtures(GRID);
        var voxels = ContourFixtures.block(30, 34, 30, 34, 30, 34);
        var types = new java.util.HashSet<Integer>();
        var cells = new java.util.HashSet<String>();
        for (var v : voxels) {
            var tet = fx.tetOf(v, DEPTH);
            types.add((int) tet.type());
            cells.add(tet.x + "," + tet.y + "," + tet.z);
        }
        var data = new ESVTBuilder(ESVTBuilder.NO_CONTOURS).buildFromVoxels(voxels, DEPTH, GRID);
        assertTrue(types.size() > 1, "the scene must put voxels of several types in the cells");
        assertTrue(data.leafCount() > cells.size(),
                   "leaves " + data.leafCount() + " must exceed the cells " + cells.size() + ": several types per cell");
    }

    @Test
    void anOldSingleRootTreeStillReadsAsBefore() {
        // A tree whose node 0 is a tetrahedron (type 0..5) is the older form: it loads and traverses from the
        // standard simplex of that type, and draws only what lies inside it
        var leaf = ContourFixtures.leafWithContour(2, 0);
        assertEquals(0, leaf.root().getTetType());
        var hits = 0;
        var tr = new ESVTTraversal();
        for (int i = 0; i < 32; i++) {
            for (int j = 0; j < 32; j++) {
                var r = tr.castRay(new ESVTRay((i + 0.5f) / 32, (j + 0.5f) / 32, -1, 0, 0, 1), leaf.nodes(), null,
                                   null, 0);
                if (r.hit) {
                    hits++;
                }
            }
        }
        assertEquals(LEGACY_HITS, hits, "the single-root form draws what it drew before the cube root");
    }

    /** The six cube-root children are t8code's six root tetrahedra: v0 = origin, v1 = e_i, v2 = e_i + e_j, v3 = (1,1,1). */
    @Test
    void theCubeRootChildrenAreTheSixKuhnRootTetrahedra() {
        for (int type = 0; type < 6; type++) {
            int ei = type / 2;
            int ej = (ei + (type % 2 == 0 ? 2 : 1)) % 3;
            float[] expected = new float[12];
            expected[3 + ei] = 1;
            expected[6 + ei] = 1;
            expected[6 + ej] = 1;
            expected[9] = expected[10] = expected[11] = 1;
            var out = new float[12];
            ESVTChildGeometry.cubeRootChildVertices(type, out);
            assertArrayEquals(expected, out, 0.0f, "type " + type);
        }
    }

    /** The reconstruction's vertex set is the vertex set lucien gives the tetrahedron, leaf by leaf. */
    @Test
    void everyDrawnLeafHasTheVerticesLucienGivesItsTetrahedron() {
        var voxels = sphereScene();
        var data = new ESVTBuilder(ESVTBuilder.NO_CONTOURS).buildFromVoxels(voxels, DEPTH, GRID);
        var drawn = reconstruct(data);
        var fx = new ContourFixtures(GRID);
        var expected = fx.leavesMeeting(voxels, DEPTH);
        assertEquals(expected.size(), drawn.leafNodes().size());
        for (int k = 0; k < drawn.leafNodes().size(); k++) {
            int node = drawn.leafNodes().get(k);
            var got = drawn.verts()[node];
            var tet = ContourFixtures.tetOfDrawn(got, drawn.types()[node]);
            var lucien = expected.get(ContourFixtures.key(tet));
            assertNotNull(lucien, "leaf " + k + " is a tetrahedron that meets a voxel");
            assertEquals(lucien.type(), drawn.types()[node], "leaf " + k + " type");
            var own = ContourFixtures.verts(lucien);
            for (int v = 0; v < 4; v++) {
                boolean found = false;
                for (int w = 0; w < 4 && !found; w++) {
                    found = Math.abs(got[3 * v] - own[3 * w]) < 1e-5f && Math.abs(got[3 * v + 1] - own[3 * w + 1]) < 1e-5f
                            && Math.abs(got[3 * v + 2] - own[3 * w + 2]) < 1e-5f;
                }
                assertTrue(found, "leaf " + k + " vertex " + v + " is not a vertex of lucien's tetrahedron");
            }
        }
    }
}
