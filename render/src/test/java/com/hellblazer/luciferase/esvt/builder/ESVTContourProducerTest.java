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
 * across, so several voxels fall in each leaf. The block's top face is the plane {@code z = unit(29) + spacing/2}.
 */
class ESVTContourProducerTest {

    private static final int GRID = 64;
    private static final int LEVEL = 5;

    private final ContourFixtures fx = new ContourFixtures(GRID);

    // Block x,y in [16,48), z in [12,30): top layer is z = 29, side faces at x/y = 16 and 47
    private final List<Point3i> block = ContourFixtures.block(16, 48, 16, 48, 12, 30);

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
    private List<int[]> topFaceLeaves() {
        var leaves = new ArrayList<int[]>();
        for (var indices : fx.groupByLeaf(block, LEVEL).values()) {
            var voxels = indices.stream().map(block::get).toList();
            boolean top = voxels.stream().anyMatch(v -> v.z == 29);
            boolean awayFromEdges = voxels.stream().allMatch(v -> v.x >= 22 && v.x <= 41 && v.y >= 22 && v.y <= 41);
            if (top && awayFromEdges) {
                leaves.add(indices.stream().mapToInt(Integer::intValue).toArray());
            }
        }
        return leaves;
    }

    @Test
    void topFaceLeafGetsUpwardNormalAndSlabOnTheFace() {
        var producer = producer(block, null, ESVTBuilder.DEFAULT_CONTOUR_ERROR);
        float zTop = fx.unit(29) + fx.spacing() / 2;

        int checked = 0;
        for (var indices : topFaceLeaves()) {
            var tet = fx.tetOf(block.get(indices[0]), LEVEL);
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
            for (int idx : indices) {
                cx += fx.unit(block.get(idx).x);
                cy += fx.unit(block.get(idx).y);
            }
            float height = ContourFixtures.heightAt(plane, cx / indices.length, cy / indices.length);
            assertEquals(zTop, height, fx.spacing() / 3,
                         "slab centre must be on the block's top face (z=" + zTop + ")");
        }
        assertTrue(checked >= 20, "expected many top-face leaves to carry a contour, got " + checked);
    }

    @Test
    void sideFaceLeafGetsSidewaysNormal() {
        var producer = producer(block, null, ESVTBuilder.DEFAULT_CONTOUR_ERROR);
        var groups = fx.groupByLeaf(block, LEVEL);
        int checked = 0;
        for (var indices : groups.values()) {
            var voxels = indices.stream().map(block::get).toList();
            // The x = 16 face, away from the top, bottom and the y edges
            if (voxels.stream().noneMatch(v -> v.x == 16)
                || !voxels.stream().allMatch(v -> v.x <= 18 && v.y >= 22 && v.y <= 41 && v.z >= 16 && v.z <= 26)) {
                continue;
            }
            var tet = fx.tetOf(voxels.get(0), LEVEL);
            int contour = contour(producer, tet, indices.stream().mapToInt(Integer::intValue).toArray());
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
        var groups = fx.groupByLeaf(block, LEVEL);
        int interior = 0;
        for (var indices : groups.values()) {
            // Every voxel of the leaf is at least three voxels inside the block
            boolean deep = indices.stream().map(block::get).allMatch(
            v -> v.x >= 19 && v.x <= 44 && v.y >= 19 && v.y <= 44 && v.z >= 15 && v.z <= 26);
            if (!deep) {
                continue;
            }
            interior++;
            var tet = fx.tetOf(block.get(indices.get(0)), LEVEL);
            assertEquals(0, contour(producer, tet, indices.stream().mapToInt(Integer::intValue).toArray()),
                         "interior leaf must have no contour even with contourError 0");
        }
        assertTrue(interior > 50, "scene must have interior leaves, got " + interior);
    }

    @Test
    void slabThatTrimsLessThanContourErrorIsSkipped() {
        // A leaf on the top face, near the middle
        int[] indices = null;
        for (var leaf : topFaceLeaves()) {
            var v = block.get(leaf[0]);
            if (v.x >= 28 && v.x <= 34 && v.y >= 28 && v.y <= 34) {
                indices = leaf;
                break;
            }
        }
        assertNotNull(indices);
        var tet = fx.tetOf(block.get(indices[0]), LEVEL);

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
        for (var indices : topFaceLeaves()) {
            var tet = fx.tetOf(block.get(indices[0]), LEVEL);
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
        for (var indices : fx.groupByLeaf(block, LEVEL).entrySet()) {
            // groupByLeaf is keyed by the leaf; any leaf with a surface voxel counts
            var tet = fx.tetOf(block.get(indices.getValue().get(0)), LEVEL);
            contour(strict, tet, indices.getValue().stream().mapToInt(Integer::intValue).toArray());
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
        for (var indices : fx.groupByLeaf(block, LEVEL).entrySet()) {
            var tet = fx.tetOf(block.get(indices.getValue().get(0)), LEVEL);
            contour(oblique, tet, indices.getValue().stream().mapToInt(Integer::intValue).toArray());
        }
        assertTrue(oblique.skippedOutOfRange() > 0, "a diagonal normal must put some planes out of range");
    }
}
