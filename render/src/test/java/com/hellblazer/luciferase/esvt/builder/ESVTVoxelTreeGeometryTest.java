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
 * A tree built from voxels is drawn over the whole cube, as the tetrahedra its voxels are in (Luciferase-r8jrw).
 *
 * <p>Before the fix the builder forced a type-0 root and retyped every leaf at its cell anchor, and the readers
 * built every node by Bey subdivision of one simplex, so about 970 of 1000 voxel leaves of the sphere scene were
 * drawn in the wrong place and a sphere drew only the one sixth of itself that lay inside the type-0 simplex.
 *
 * <ul>
 *   <li>{@link #everyVoxelIsInsideTheLeafTheReadersDrawForIt}: the reader's own reconstruction from node 0 puts each
 *       voxel inside its leaf.</li>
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

    /** What the readers draw for each node: vertices per node index, and which node indices are leaves. */
    private record Drawn(float[][] verts, byte[] types, List<Integer> leafNodes) {}

    /** Rebuild every node's tetrahedron from node 0 as ESVTTraversal does, and check each stored type on the way. */
    private static Drawn reconstruct(ESVTData data) {
        var nodes = data.nodes();
        var verts = new float[nodes.length][];
        var types = new byte[nodes.length];
        var leaves = new ArrayList<Integer>();
        assertEquals(ESVTNodeUnified.CUBE_ROOT_TYPE, nodes[0].getTetType(), "node 0 is the cube root");
        verts[0] = new float[12];
        types[0] = ESVTNodeUnified.CUBE_ROOT_TYPE;
        var work = new ArrayDeque<Integer>();
        work.add(0);
        while (!work.isEmpty()) {
            int idx = work.poll();
            var node = nodes[idx];
            for (int pos = 0; pos < 8; pos++) {
                if (!node.hasChild(pos)) {
                    continue;
                }
                int child = node.getChildIndex(pos, idx, data.farPointers());
                var out = new float[12];
                ESVTChildGeometry.childVertices(verts[idx], pos, types[idx], out);
                verts[child] = out;
                types[child] = (byte) ESVTChildGeometry.childType(types[idx], pos);
                assertEquals(types[child], nodes[child].getTetType(),
                             "node " + child + " is stored with the type its parent derives for slot " + pos);
                if (node.isChildLeaf(pos)) {
                    leaves.add(child);
                } else {
                    work.add(child);
                }
            }
        }
        leaves.sort(Integer::compare);
        return new Drawn(verts, types, leaves);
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

        // The leaves of the tree are the distinct tetrahedra (cell and type) the voxels fall in, counted here from
        // the located tetrahedra and not from the builder
        var fx = new ContourFixtures(GRID);
        int expectedLeaves = fx.groupByLeaf(voxels, DEPTH).size();
        assertEquals(expectedLeaves, data.leafCount(), scene + ": one leaf per distinct tetrahedron holding voxels");
        assertEquals(expectedLeaves, drawn.leafNodes.size(), scene + ": the reader reaches every leaf");

        // Every voxel centre is inside at least one drawn leaf (and a leaf holds the voxels located in it)
        int notInside = 0;
        for (var voxel : voxels) {
            var p = frame.toUnitCube(voxel);
            boolean found = false;
            for (int leaf : drawn.leafNodes) {
                if (inside(drawn.verts[leaf], p)) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                notInside++;
            }
        }
        assertEquals(0, notInside, scene + ": voxels outside every drawn leaf");

        // The voxel the builder records for leaf k is inside the tetrahedron drawn for the k-th leaf node
        int wrongLeaf = 0;
        for (int k = 0; k < drawn.leafNodes.size(); k++) {
            var voxel = new Point3i(data.getLeafVoxelX(k), data.getLeafVoxelY(k), data.getLeafVoxelZ(k));
            if (!inside(drawn.verts[drawn.leafNodes.get(k)], frame.toUnitCube(voxel))) {
                wrongLeaf++;
            }
        }
        assertEquals(0, wrongLeaf, scene + ": leaf voxels outside the leaf that records them");
        System.out.printf("DRAWN %s: %d voxels, %d leaves, %d nodes, all voxels inside their leaf%n", scene,
                          voxels.size(), data.leafCount(), data.nodeCount());
    }

    @Test
    void everyVoxelIsInsideTheLeafTheReadersDrawForIt() {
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
        for (int leaf : drawn.leafNodes) {
            seen[drawn.types[leaf]] = true;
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
                        int hitOutside, double meanSurfaceDistance, double maxSurfaceDistance, int measured) {}

    /**
     * Cast the camera's rays at the sphere of {@code radius} around {@code centre} (unit cube). The drawn solid is
     * the leaves that hold the voxels, so it reaches up to one leaf past the sphere of voxel centres. Stated
     * tolerance: the hit count lies between the analytic silhouette count at {@code radius} and at
     * {@code radius + leaf}; a ray within half a leaf of the centre-to-surface depth must hit; a ray beyond
     * {@code radius + 1.5 leaf} must miss. Each hit point's distance from the sphere is measured.
     */
    private static Pass cast(ESVTData data, boolean useContours, float[] centre, float radius, Camera camera) {
        var tr = new ESVTTraversal();
        float[] d = camera.unit();
        float[] up = Math.abs(d[2]) < 0.9f ? new float[] { 0, 0, 1 } : new float[] { 1, 0, 0 };
        float ux = d[1] * up[2] - d[2] * up[1], uy = d[2] * up[0] - d[0] * up[2], uz = d[0] * up[1] - d[1] * up[0];
        float un = (float) Math.sqrt(ux * ux + uy * uy + uz * uz);
        ux /= un;
        uy /= un;
        uz /= un;
        float vx = d[1] * uz - d[2] * uy, vy = d[2] * ux - d[0] * uz, vz = d[0] * uy - d[1] * ux;
        float reach = radius + 3 * LEAF;
        int analytic = 0, inner = 0, outer = 0, hits = 0, missedInner = 0, hitOutside = 0, measured = 0;
        double sum = 0, max = 0;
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
                    inner++;
                }
                if (perp <= radius + LEAF) {
                    outer++;
                }
                boolean mustHit = perp <= radius - 0.5f * LEAF;
                boolean mayHit = perp <= radius + 1.5f * LEAF;
                analytic = inner;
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
                    max = Math.max(max, dist);
                    measured++;
                } else if (mustHit) {
                    missedInner++;
                }
            }
        }
        return new Pass(RAYS_ACROSS * RAYS_ACROSS, analytic, inner, outer, hits, missedInner, hitOutside,
                        measured == 0 ? 0 : sum / measured, max, measured);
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
        float[] centre = frame.toUnitCube(voxelCentre);
        float radius = voxelRadius * frame.scale() / ContourFixtures.COORDINATE_RANGE;
        for (var camera : CAMERAS) {
            var pass = cast(data, false, centre, radius, camera);
            System.out.printf("SPHERE %s dir=(%.1f,%.1f,%.1f): analytic %d hits, bracket %d..%d, drawn %d; "
                              + "hit-to-surface mean %.4f max %.4f (leaf %.4f)%n", scene, camera.dx, camera.dy,
                              camera.dz, pass.analyticHits, pass.innerRequired, pass.outerAllowed, pass.hits,
                              pass.meanSurfaceDistance, pass.maxSurfaceDistance, LEAF);
            assertEquals(0, pass.missedInner, scene + " " + camera + ": rays through the solid core that miss");
            assertEquals(0, pass.hitOutside, scene + " " + camera + ": hits beyond a leaf and a half of the sphere");
            assertTrue(pass.hits >= pass.innerRequired && pass.hits <= pass.outerAllowed,
                       scene + " " + camera + ": " + pass.hits + " hits, the analytic silhouette allows "
                       + pass.innerRequired + ".." + pass.outerAllowed);
            assertTrue(pass.hits <= 1.05 * observedMaxHits,
                       scene + " " + camera + ": " + pass.hits + " hits, more than 5% above the " + observedMaxHits
                       + " seen when this was written");
            assertTrue(pass.maxSurfaceDistance <= 1.5 * LEAF,
                       scene + " " + camera + ": a hit " + pass.maxSurfaceDistance + " from the surface");
        }
    }

    @Test
    void aSphereIsDrawnAsASphereFromEveryDirection() {
        assertSphereDrawn("sphere", sphereScene(), new Point3i(32, 32, 32), 14f, 942);
        assertSphereDrawn("off-centre sphere", offCentreSphereScene(), new Point3i(14, 46, 20), 9f, 732);
    }

    @Test
    void contoursPutTheHitsCloserToTheSphere() {
        var voxels = sphereScene();
        var plainData = new ESVTBuilder(ESVTBuilder.NO_CONTOURS).buildFromVoxels(voxels, DEPTH, GRID);
        var contouredData = new ESVTBuilder().buildFromVoxels(voxels, DEPTH, GRID);
        assertTrue(contouredData.hasContours(), "the scene carries contours");
        assertEquals(plainData.nodeCount(), contouredData.nodeCount(), "contours change no node");
        var frame = ESVTBuilder.voxelFrame(voxels, GRID);
        float[] centre = frame.toUnitCube(new Point3i(32, 32, 32));
        float radius = 14f * frame.scale() / ContourFixtures.COORDINATE_RANGE;

        double plainSum = 0, contouredSum = 0;
        int plainN = 0, contouredN = 0, plainHits = 0, contouredHits = 0;
        for (var camera : CAMERAS) {
            var plain = cast(plainData, false, centre, radius, camera);
            var contoured = cast(contouredData, true, centre, radius, camera);
            plainSum += plain.meanSurfaceDistance * plain.measured;
            plainN += plain.measured;
            contouredSum += contoured.meanSurfaceDistance * contoured.measured;
            contouredN += contoured.measured;
            plainHits += plain.hits;
            contouredHits += contoured.hits;
            assertEquals(plain.hits, contoured.hits, "a contour never removes or adds a hit");
        }
        double plainMean = plainSum / plainN, contouredMean = contouredSum / contouredN;
        System.out.printf("CONTOURS: %d hits both; mean distance of the hit to the analytic sphere: plain %.5f, "
                          + "contoured %.5f (%.1f%% closer); leaf %.4f%n", plainHits, plainMean, contouredMean,
                          100.0 * (1 - contouredMean / plainMean), LEAF);
        assertEquals(plainHits, contouredHits);
        // 17.4 percent closer when this was written; a contour that helped by a fraction of a percent would pass a
        // bare "closer than"
        assertTrue(contouredMean <= 0.9 * plainMean, "contoured " + contouredMean + " is not at least 10% closer than plain "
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

    /** The reconstruction's vertex set is the vertex set lucien gives the located tetrahedron, leaf by leaf. */
    @Test
    void everyDrawnLeafHasTheVerticesLucienGivesItsTetrahedron() {
        var voxels = sphereScene();
        var data = new ESVTBuilder(ESVTBuilder.NO_CONTOURS).buildFromVoxels(voxels, DEPTH, GRID);
        var drawn = reconstruct(data);
        var fx = new ContourFixtures(GRID);
        for (int k = 0; k < drawn.leafNodes.size(); k++) {
            var voxel = new Point3i(data.getLeafVoxelX(k), data.getLeafVoxelY(k), data.getLeafVoxelZ(k));
            var tet = fx.tetOf(voxel, DEPTH);
            assertEquals(tet.type(), drawn.types[drawn.leafNodes.get(k)], "leaf " + k + " type");
            var own = ContourFixtures.verts(tet);
            var got = drawn.verts[drawn.leafNodes.get(k)];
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
