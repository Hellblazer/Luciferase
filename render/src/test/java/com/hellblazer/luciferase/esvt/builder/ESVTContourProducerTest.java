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
package com.hellblazer.luciferase.esvt.builder;

import com.hellblazer.luciferase.geometry.Point3i;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import org.junit.jupiter.api.Test;

import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests the geometry of one leaf contour: normal, slab position and width, the trim rule, and the rule that a
 * caller normal wins over the occupancy gradient (Luciferase-r8jrw).
 *
 * <p>The scene is a block of voxels in a 64-voxel grid read at depth 5, where a leaf tetrahedron is about 2.5 voxels
 * across, so several voxels fall in each leaf. The block's top face is the plane {@code z = unit(29) + spacing}: voxel 29 is the box from {@code unit(29)} up one
 * spacing.
 */
class ESVTContourProducerTest {

    private static final int GRID = 64;
    private static final int LEVEL = 5;

    private final ContourFixtures fx = new ContourFixtures(GRID);

    // Block x,y in [16,48), z in [12,30): top layer is z = 29, side faces at x/y = 16 and 47
    private final List<Point3i> block = ContourFixtures.block(16, 48, 16, 48, 12, 30);

    private static java.util.Map<String, ContourFixtures.Group> groups;

    /** The leaves of the level that meet a voxel box, each with the voxels that meet it (built once). */
    private java.util.Collection<ContourFixtures.Group> leaves() {
        if (groups == null) {
            groups = fx.groupMeeting(block, LEVEL);
        }
        return groups.values();
    }

    private ESVTContourProducer producer(List<Point3i> voxels, List<Vector3f> normals, float contourError,
                                         float scale) {
        return new ESVTContourProducer(voxels, normals, contourError, scale, fx.offset(), fx.offset(), fx.offset());
    }

    private static int contour(ESVTContourProducer producer, Tet tet, int[] indices) {
        var cell = ContourFixtures.cell(tet);
        return producer.contourFor(ContourFixtures.verts(tet), cell[0], cell[1], cell[2], indices);
    }

    private ESVTContourProducer producer(List<Point3i> voxels, List<Vector3f> normals, float contourError) {
        return producer(voxels, normals, contourError, fx.scale());
    }

    /** Leaves holding a top-layer voxel (z = 29), every voxel of which is away from the block's side edges. */
    private List<ContourFixtures.Group> topFaceLeaves() {
        var leaves = new ArrayList<ContourFixtures.Group>();
        for (var group : leaves()) {
            var voxels = group.indices().stream().map(block::get).toList();
            boolean top = voxels.stream().anyMatch(v -> v.z == 29);
            boolean awayFromEdges = voxels.stream().allMatch(v -> v.x >= 22 && v.x <= 41 && v.y >= 22 && v.y <= 41);
            if (top && awayFromEdges) {
                leaves.add(group);
            }
        }
        return leaves;
    }

    /** True when the height {@code z} (unit cube) is strictly inside the tetrahedron's z extent. */
    private static boolean crosses(Tet tet, float z) {
        double lo = Double.MAX_VALUE, hi = -Double.MAX_VALUE;
        for (var c : tet.coordinates()) {
            lo = Math.min(lo, c.z);
            hi = Math.max(hi, c.z);
        }
        return lo / ContourFixtures.COORDINATE_RANGE < z - 1e-4 && hi / ContourFixtures.COORDINATE_RANGE > z + 1e-4;
    }

    @Test
    void topFaceLeafGetsUpwardNormalAndSlabOnTheFace() {
        var producer = producer(block, null, ESVTBuilder.DEFAULT_CONTOUR_ERROR);
        float zTop = fx.unit(29) + fx.spacing();

        int checked = 0;
        for (var group : topFaceLeaves()) {
            var tet = group.tet();
            if (!crosses(tet, zTop)) {
                continue;  // a tetrahedron wholly under the face meets the top voxels' boxes but not the face
            }
            var indices = group.indexArray();
            int contour = contour(producer, tet, indices);
            if (contour == 0) {
                continue;  // skipped by the trim rule or the encodable range; counted below
            }
            checked++;
            var plane = ContourFixtures.plane(contour, tet);
            assertTrue(plane[2] > 0.98f, "normal must point up, got (" + plane[0] + "," + plane[1] + "," + plane[2] + ")");
            // The plane is quantised with the normal (a 6-bit component per axis), so it tilts a little; judge
            // its height over the centroid of the leaf's voxels. It must be on the top face within a third of a voxel.
            float cx = 0, cy = 0;
            int surfaceVoxels = 0;
            for (int idx : indices) {
                if (block.get(idx).z == 29) {
                    cx += fx.centre(block.get(idx).x);
                    cy += fx.centre(block.get(idx).y);
                    surfaceVoxels++;
                }
            }
            float height = ContourFixtures.heightAt(plane, cx / surfaceVoxels, cy / surfaceVoxels);
            assertEquals(zTop, height, fx.spacing() / 3,
                         "slab centre must be on the block's top face (z=" + zTop + ")");
        }
        assertTrue(checked >= 20, "expected many top-face leaves to carry a contour, got " + checked);
    }

    @Test
    void sideFaceLeafGetsSidewaysNormal() {
        var producer = producer(block, null, ESVTBuilder.DEFAULT_CONTOUR_ERROR);
        int checked = 0;
        for (var group : leaves()) {
            var indices = group.indices();
            var voxels = indices.stream().map(block::get).toList();
            // The x = 16 face, away from the top, bottom and the y edges
            if (voxels.stream().noneMatch(v -> v.x == 16)
                || !voxels.stream().allMatch(v -> v.x <= 18 && v.y >= 22 && v.y <= 41 && v.z >= 16 && v.z <= 26)) {
                continue;
            }
            var tet = group.tet();
            int contour = contour(producer, tet, group.indexArray());
            if (contour == 0) {
                continue;
            }
            checked++;
            var plane = ContourFixtures.plane(contour, tet);
            assertTrue(plane[0] < -0.98f, "normal must point to -x, got (" + plane[0] + "," + plane[1] + "," + plane[2] + ")");
        }
        assertTrue(checked >= 10, "expected side-face leaves to carry a contour, got " + checked);
    }

    @Test
    void interiorLeafHasNoContour() {
        var producer = producer(block, null, 0.0f);
        int interior = 0;
        for (var group : leaves()) {
            var indices = group.indices();
            // Every voxel of the leaf is at least three voxels inside the block
            boolean deep = indices.stream().map(block::get).allMatch(
            v -> v.x >= 19 && v.x <= 44 && v.y >= 19 && v.y <= 44 && v.z >= 15 && v.z <= 26);
            if (!deep) {
                continue;
            }
            interior++;
            assertEquals(0, contour(producer, group.tet(), group.indexArray()),
                         "interior leaf must have no contour even with contourError 0");
        }
        assertTrue(interior > 50, "scene must have interior leaves, got " + interior);
    }

    @Test
    void slabThatTrimsLessThanContourErrorIsSkipped() {
        // A leaf on the top face, near the middle
        int[] indices = null;
        Tet tet = null;
        for (var leaf : topFaceLeaves()) {
            var v = block.get(leaf.indices().get(0));
            if (v.x >= 28 && v.x <= 34 && v.y >= 28 && v.y <= 34) {
                indices = leaf.indexArray();
                tet = leaf.tet();
                break;
            }
        }
        assertNotNull(indices);

        // Fine voxels (the real spacing): the slab is a fraction of the tetrahedron, so it trims a lot
        assertNotEquals(0, contour(producer(block, null, 0.1f), tet, indices), "a thin slab must be kept");

        // Voxels as coarse as the whole tetrahedron: the slab clipped to the tetrahedron covers all of it
        float coarse = 4.0f * tet.length();
        assertEquals(0, contour(producer(block, null, 0.1f, coarse), tet, indices),
                     "a slab that trims nothing must be skipped");
        // contourError 1.0 disables contours whatever the slab
        assertEquals(0, contour(producer(block, null, 1.0f), tet, indices));
    }

    @Test
    void callerNormalWinsOverTheGradient() {
        // The gradient of the block's top face is +z; the caller says +x
        var normals = new ArrayList<Vector3f>();
        for (int i = 0; i < block.size(); i++) {
            normals.add(new Vector3f(1, 0, 0));
        }
        var producer = producer(block, normals, 0.0f);
        int checked = 0;
        for (var group : topFaceLeaves()) {
            var tet = group.tet();
            var indices = group.indexArray();
            int contour = contour(producer, tet, indices);
            if (contour == 0) {
                continue;
            }
            checked++;
            var plane = ContourFixtures.plane(contour, tet);
            assertTrue(plane[0] > 0.98f, "caller normal +x must win over the +z gradient, got ("
                                         + plane[0] + "," + plane[1] + "," + plane[2] + ")");
        }
        assertTrue(checked >= 20, "got " + checked);
    }

    @Test
    void callerNormalMakesAnInteriorVoxelASurfaceVoxel() {
        // Without a caller normal an interior voxel has no normal; with one it does
        var interior = new Point3i(32, 32, 20);
        var none = producer(block, null, 0.0f);
        int interiorIdx = block.indexOf(interior);
        assertNull(none.voxelNormal(interiorIdx), "an interior voxel has no gradient normal");

        var normals = new ArrayList<Vector3f>();
        for (int i = 0; i < block.size(); i++) {
            normals.add(i == interiorIdx ? new Vector3f(0, 0, 5) : null);
        }
        var given = producer(block, normals, 0.0f).voxelNormal(interiorIdx);
        assertNotNull(given);
        assertEquals(1.0f, given.length(), 1e-5f, "a caller normal is normalised");
        assertEquals(1.0f, given.z, 1e-5f);
    }

    @Test
    void zeroCallerNormalFallsBackToTheGradient() {
        var normals = new ArrayList<Vector3f>();
        for (int i = 0; i < block.size(); i++) {
            normals.add(new Vector3f());
        }
        var top = new Point3i(32, 32, 29);
        var n = producer(block, normals, 0.0f).voxelNormal(block.indexOf(top));
        assertNotNull(n);
        assertTrue(n.z > 0.99f, "gradient of the top face is +z, got " + n);
    }

    @Test
    void countsLeavesSkippedByTheTrimRuleAndByTheRange() {
        var topLeaves = topFaceLeaves();
        // Trim: with contourError 1.0 nothing can be trimmed enough
        var strict = producer(block, null, 1.0f);
        for (var group : leaves()) {
            contour(strict, group.tet(), group.indexArray());
        }
        assertTrue(strict.skippedByTrim() >= topLeaves.size(), "trim skips: " + strict.skippedByTrim());
        assertEquals(0, strict.skippedOutOfRange());

        // Range: a diagonal normal puts planes beyond +-48 normal units for leaves far from the anchor
        var diagonal = new Vector3f(1, 1, 1);
        diagonal.normalize();
        var normals = new ArrayList<Vector3f>();
        for (int i = 0; i < block.size(); i++) {
            normals.add(diagonal);
        }
        var oblique = producer(block, normals, 0.0f);
        for (var group : leaves()) {
            contour(oblique, group.tet(), group.indexArray());
        }
        assertTrue(oblique.skippedOutOfRange() > 0, "a diagonal normal must put some planes out of range");
    }

    /**
     * A voxel outside the leaf puts surface in it when its box, grown by {@link ESVTContourProducer#SURFACE_REACH},
     * meets the leaf: the surface lies up to that far past a box. The leaf is the root tetrahedron, three voxels
     * across. Voxel V = (0,1,1) meets it and carries the normal; voxel W = (3,1,1) is across the leaf's x = 1 face, and
     * only its grown box reaches in. With W the slab spans the leaf along x, so the trim rule skips the contour; with W
     * one voxel farther (4,1,1) its grown box stays out and the slab is kept.
     */
    @Test
    void aVoxelAcrossAFaceOfTheLeafWidensTheSlabByItsReach() {
        float scale = ContourFixtures.COORDINATE_RANGE / 3f;
        var voxels = List.of(new Point3i(0, 1, 1), new Point3i(3, 1, 1));
        var normals = new ArrayList<Vector3f>();
        normals.add(new Vector3f(1, 0, 0));
        normals.add(null);
        var root = new Tet(0, 0, 0, (byte) 0, (byte) 0);
        var cell = ContourFixtures.cell(root);

        var touching = new ESVTContourProducer(voxels, normals, 0.1f, scale, 0f, 0f, 0f);
        assertEquals(0, touching.contourFor(ContourFixtures.verts(root), cell[0], cell[1], cell[2], new int[] { 0 }),
                     "the slab covers the leaf along x");
        assertEquals(1, touching.skippedByTrim());

        // the same leaf with W one voxel farther: its reach (2.5 voxels from the leaf's face at 3) stops short of it
        var apart = new ESVTContourProducer(List.of(voxels.get(0), new Point3i(4, 1, 1)), normals, 0.1f, scale, 0f, 0f,
                                            0f);
        assertNotEquals(0, apart.contourFor(ContourFixtures.verts(root), cell[0], cell[1], cell[2], new int[] { 0 }),
                        "a voxel beyond the reach leaves the slab trimmed");
    }

    /**
     * The padding of the slab past the farthest clipped vertex has a floor for the float error of the readers' plane
     * test: 2e-6 of the unit cube, which in units of the leaf is 2e-6 / h, so it grows as the leaf shrinks (see
     * {@link ESVTContourProducer#slabPad}).
     */
    @Test
    void theSlabPadCoversTheFloatErrorOfAReaderAtEveryDepth() {
        for (int depth = 1; depth <= 14; depth++) {
            double h = 1.0 / (1 << depth);
            double pad = ESVTContourProducer.slabPad(h);
            assertTrue(pad >= 1e-4, "depth " + depth + ": pad " + pad + " is under 1e-4 of the leaf");
            assertTrue(pad * h >= ESVTContourProducer.FLOAT_PLANE_ERROR,
                       "depth " + depth + ": pad " + pad + " leaves " + pad * h + " of the unit cube, under the float error "
                       + ESVTContourProducer.FLOAT_PLANE_ERROR);
        }
    }

    /** The contour's slab holds the point {@code p} (unit cube, the leaf's anchor at the origin and size 1)? */
    private static boolean slabHolds(int contour, double[] p) {
        var n = com.hellblazer.luciferase.esvt.core.ESVTContour.decodeNormal(contour);
        var pt = com.hellblazer.luciferase.esvt.core.ESVTContour.decodePosThick(contour);
        double s = n.x * p[0] + n.y * p[1] + n.z * p[2];
        return Math.abs(s - pt[0]) <= pt[1] / 2;
    }

    /**
     * A triangle that only touches a leaf, along an edge the leaf shares with others or at one of its vertices, has
     * its contact in the closure of the leaf, and a ray that runs in a face plane enters the leaves that have that
     * face and not the ones that only touch it. So the leaf needs a slab that holds the contact, not the empty slab.
     * (Depth 9, the sheet of {@code ESVTContourClipTest}: 9 of 698 rays missed, because the leaves the rays entered held
     * the contact on the cube diagonal and had the empty slab.)
     */
    @Test
    void aTriangleThatOnlyTouchesTheLeafGetsASlabHoldingTheContact() {
        float range = 1 << 21;
        var voxels = List.of(new Point3i(0, 0, 0));
        // the type 0 tetrahedron of the unit cube: x >= z >= y
        var tet = new float[] { 0, 0, 0, 1, 0, 0, 1, 0, 1, 1, 1, 1 };
        // plane x = y holds the cube diagonal (0,0,0)-(1,1,1), which the tetrahedron has as an edge and which is the
        // only place it meets that plane
        var edgeTriangle = new double[] { -1, -1, 2, 2, 2, 2, 0.5, 0.5, -3 };
        // plane x = 0 meets the tetrahedron in the vertex (0,0,0) (a plane through (1,1,1) puts the slab out of the
        // encodable range of the contour, and the leaf then has no contour at all)
        var vertexTriangle = new double[] { 0, -1, -1, 0, 1, -1, 0, 0, 2 };
        for (var c : new Object[][] { { edgeTriangle, new double[] { 0.5, 0.5, 0.5 }, "an edge" },
                                      { vertexTriangle, new double[] { 0, 0, 0 }, "a vertex" } }) {
            var t = (double[]) c[0];
            var tetreeUnits = new double[9];
            for (int i = 0; i < 9; i++) {
                tetreeUnits[i] = t[i] * range;
            }
            var producer = new ESVTContourProducer(voxels, null, 0.001f, range / 64, 0f, 0f, 0f, tetreeUnits);
            int contour = producer.contourFor(tet, 0f, 0f, 0f, new int[] { 0 }, new int[] { 0 });
            assertNotEquals(ESVTContourProducer.EMPTY_SLAB, contour, "a triangle touching the leaf at " + c[2]
                                                                     + " is not 'no triangle crosses the leaf'");
            assertNotEquals(0, contour, "a contour is written for the contact at " + c[2]);
            assertTrue(slabHolds(contour, (double[]) c[1]), "the slab holds the contact at " + c[2]);
        }
        // a triangle that does not reach the leaf at all
        var far = new double[] { 5, 5, 5, 6, 5, 5, 5, 6, 5 };
        for (int i = 0; i < 9; i++) {
            far[i] *= range;
        }
        var producer = new ESVTContourProducer(voxels, null, 0.001f, range / 64, 0f, 0f, 0f, far);
        assertEquals(ESVTContourProducer.EMPTY_SLAB, producer.contourFor(tet, 0f, 0f, 0f, new int[] { 0 }, new int[] { 0 }),
                     "a triangle that does not touch the leaf leaves it the empty slab");
    }
}
