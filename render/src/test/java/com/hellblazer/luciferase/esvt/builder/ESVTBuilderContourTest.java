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

import com.hellblazer.luciferase.esvt.core.ESVTContour;
import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.geometry.Point3i;
import org.junit.jupiter.api.Test;

import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests that {@link ESVTBuilder#buildFromVoxels} emits contours on surface leaves only, in the contour frame
 * (Luciferase-r8jrw). A plane scene (a block of voxels) and a sphere scene are built at depth 5 on a 64-voxel grid,
 * where a leaf cell is about 2.5 voxels across.
 *
 * <p>The rendered geometry of a tree built from voxels differs from the voxels' own cells for most leaves (see
 * {@code ESVTBuilder.attachContours}), so these tests judge contours in the leaf's cell frame: anchor of the cell,
 * units of the cell size. Where the readers draw the cell is checked by {@code ESVTContourTraversalTest} on a tree
 * whose geometry is exact.
 */
class ESVTBuilderContourTest {

    private static final int GRID = 64;
    private static final int DEPTH = 5;

    private final ContourFixtures fx = new ContourFixtures(GRID);

    // Block x,y in [16,48), z in [12,30): top layer z = 29
    private final List<Point3i> block = ContourFixtures.block(16, 48, 16, 48, 12, 30);
    private final ESVTData blockData = new ESVTBuilder().buildFromVoxels(block, DEPTH, GRID);

    private static boolean isLeaf(ESVTData data, int node) {
        return data.nodes()[node].getChildMask() == 0;
    }

    /** Index of the leaf with ordinal {@code k}, counting leaves in node order (the order of leafVoxelCoords). */
    private static int[] leafNodeIndices(ESVTData data) {
        var indices = new int[data.leafCount()];
        int k = 0;
        for (int i = 0; i < data.nodes().length; i++) {
            if (isLeaf(data, i)) {
                indices[k++] = i;
            }
        }
        assertEquals(data.leafCount(), k);
        return indices;
    }

    @Test
    void contoursSitOnSurfaceLeavesOnly() {
        var data = blockData;
        assertTrue(data.hasContours(), "a block of voxels has surface leaves");
        int contoured = 0;
        for (int i = 0; i < data.nodes().length; i++) {
            var node = data.nodes()[i];
            if (!isLeaf(data, i)) {
                assertEquals(0, node.getContourMask(), "internal node " + i + " must carry no contour");
                continue;
            }
            if (node.getContourMask() == 0) {
                continue;
            }
            contoured++;
            assertEquals(0xF, node.getContourMask(), "a contoured leaf fills all four face slots");
            int ptr = node.getContourPtr();
            assertTrue(ptr + 3 < data.contours().length, "contour pointer inside the array");
            int value = data.contours()[ptr];
            assertTrue(ESVTContour.isValid(value));
            for (int face = 1; face < 4; face++) {
                assertEquals(value, data.contours()[ptr + face], "the same slab in every face slot");
            }
        }
        assertTrue(contoured > 0);
        assertEquals(4 * distinctBlocks(data), data.contourCount(), "four contour values per distinct block, none orphaned");
    }

    private static int contouredLeaves(ESVTData data) {
        int leaves = 0;
        for (var node : data.nodes()) {
            if (node.getContourMask() != 0) {
                leaves++;
            }
        }
        return leaves;
    }

    private static int distinctBlocks(ESVTData data) {
        var pointers = new java.util.HashSet<Integer>();
        for (var node : data.nodes()) {
            if (node.getContourMask() != 0) {
                pointers.add(node.getContourPtr());
            }
        }
        return pointers.size();
    }

    @Test
    void leavesWithTheSameContourShareOneBlock() {
        var data = blockData;
        int contoured = 0;
        var firstLeafOfBlock = new java.util.HashMap<Integer, Integer>();
        for (int i = 0; i < data.nodes().length; i++) {
            var node = data.nodes()[i];
            if (node.getContourMask() == 0) {
                continue;
            }
            contoured++;
            int value = data.contours()[node.getContourPtr()];
            // A block holds one value four times, and no two blocks hold the same value
            firstLeafOfBlock.merge(node.getContourPtr(), value, (a, b) -> a);
            for (int face = 1; face < 4; face++) {
                assertEquals(value, data.contours()[node.getContourPtr() + face]);
            }
        }
        assertEquals(firstLeafOfBlock.size(), new java.util.HashSet<>(firstLeafOfBlock.values()).size(),
                     "two blocks with the same value: the builder should have shared one");
        assertTrue(firstLeafOfBlock.size() * 3 < contoured,
                   "a flat block face repeats its slab: " + contoured + " leaves, " + firstLeafOfBlock.size() + " blocks");
    }

    @Test
    void interiorLeavesGetNoContour() {
        var data = blockData;
        var leaves = leafNodeIndices(data);
        int deep = 0;
        for (int k = 0; k < leaves.length; k++) {
            int x = data.leafVoxelCoords()[3 * k], y = data.leafVoxelCoords()[3 * k + 1], z = data.leafVoxelCoords()[3 * k + 2];
            // The leaf's cell is 2.5 voxels across: a representative voxel 5 inside the block puts every voxel
            // of the cell at least 2.5 inside, so none is a surface voxel
            if (x >= 21 && x <= 42 && y >= 21 && y <= 42 && z >= 17 && z <= 24) {
                deep++;
                assertEquals(0, data.nodes()[leaves[k]].getContourMask(), "interior leaf " + k + " has a contour");
            }
        }
        assertTrue(deep > 100, "scene must have interior leaves, got " + deep);
    }

    @Test
    void topFaceLeavesCarryUpwardNormalAndSlabOnTheFace() {
        var data = blockData;
        var drawn = ContourFixtures.reconstruct(data);
        // Voxel 29 is the top layer: its box ends at unit(29) + spacing
        float zTop = fx.unit(29) + fx.spacing();
        float xyLow = fx.unit(22), xyHigh = fx.unit(42);
        int surface = 0, contoured = 0;
        for (int node : drawn.leafNodes()) {
            var v = drawn.verts()[node];
            float cx = 0, cy = 0, minZ = Float.MAX_VALUE, maxZ = -Float.MAX_VALUE;
            for (int i = 0; i < 4; i++) {
                cx += v[3 * i] / 4;
                cy += v[3 * i + 1] / 4;
                minZ = Math.min(minZ, v[3 * i + 2]);
                maxZ = Math.max(maxZ, v[3 * i + 2]);
            }
            // The leaves the top face crosses, away from the side edges
            if (cx < xyLow || cx > xyHigh || cy < xyLow || cy > xyHigh || minZ > zTop - 1e-4f || maxZ < zTop + 1e-4f) {
                continue;
            }
            surface++;
            var tetNode = data.nodes()[node];
            if (tetNode.getContourMask() == 0) {
                continue;
            }
            contoured++;
            int contour = data.contours()[tetNode.getContourPtr()];
            var normal = ESVTContour.decodeNormal(contour);
            float magnitude = normal.length();
            assertTrue(normal.z / magnitude > 0.98f, "top face normal must point up: " + normal);

            // Plane height over the leaf's centroid, from the contour decoded in the leaf's own frame
            var tet = ContourFixtures.tetOfDrawn(v, drawn.types()[node]);
            var plane = ContourFixtures.plane(contour, tet);
            float height = ContourFixtures.heightAt(plane, cx, cy);
            assertEquals(zTop, height, fx.spacing() / 3, "slab centre must be on the block's top face");
        }
        assertTrue(surface >= 50, "scene must have top-face leaves, got " + surface);
        assertTrue(contoured >= surface * 0.9, "most top-face leaves must carry a contour: " + contoured + " of " + surface);
    }

    @Test
    void sphereLeavesCarryRadialNormals() {
        var voxels = ContourFixtures.sphere(32, 32, 32, 14f);
        var data = new ESVTBuilder().buildFromVoxels(voxels, DEPTH, GRID);
        var leaves = leafNodeIndices(data);
        int contoured = 0, radial = 0;
        for (int k = 0; k < leaves.length; k++) {
            var node = data.nodes()[leaves[k]];
            if (node.getContourMask() == 0) {
                continue;
            }
            contoured++;
            float dx = data.leafVoxelCoords()[3 * k] - 32f, dy = data.leafVoxelCoords()[3 * k + 1] - 32f,
                  dz = data.leafVoxelCoords()[3 * k + 2] - 32f;
            float r = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
            // Contours sit on the outer shell: the cell is 2.5 voxels across, so its voxels are within 3 of the rim
            assertTrue(r > 14f - 4.5f, "contoured leaf at radius " + r + " voxels is not near the rim");
            var normal = ESVTContour.decodeNormal(data.contours()[node.getContourPtr()]);
            normal.normalize();
            if (normal.x * dx / r + normal.y * dy / r + normal.z * dz / r > 0.8f) {
                radial++;
            }
        }
        assertTrue(contoured >= 40, "sphere must have surface leaves with contours, got " + contoured);
        assertTrue(radial >= contoured * 0.9, "normals must follow the radius: " + radial + " of " + contoured);
    }

    @Test
    void contourErrorGatesSlabsThatTrimLittle() {
        int none = contouredLeaves(new ESVTBuilder(ESVTBuilder.NO_CONTOURS).buildFromVoxels(block, DEPTH, GRID));
        int all = contouredLeaves(new ESVTBuilder(0.0f).buildFromVoxels(block, DEPTH, GRID));
        int dflt = contouredLeaves(blockData);
        int strict = contouredLeaves(new ESVTBuilder(0.95f).buildFromVoxels(block, DEPTH, GRID));
        assertEquals(0, none, "contourError 1.0 disables contours");
        assertTrue(all >= dflt, "a lower threshold keeps at least as many contours");
        assertTrue(dflt > strict, "a slab thinner than 5% of the tetrahedron trims 95% or more: " + dflt + " vs " + strict);
        assertEquals(0, strict, "no slab of this scene trims 95% of its leaf");
    }

    @Test
    void callerNormalsWinOverTheGradient() {
        var up = new ArrayList<Vector3f>();
        var sideways = new ArrayList<Vector3f>();
        for (int i = 0; i < block.size(); i++) {
            up.add(new Vector3f(0, 0, 1));
            sideways.add(new Vector3f(1, 0, 0));
        }
        // With +x on every voxel every contour is a +x contour, including the top face the gradient says is +z
        var data = new ESVTBuilder().buildFromVoxels(block, DEPTH, GRID, sideways);
        assertTrue(data.hasContours());
        for (int i = 0; i < data.nodes().length; i++) {
            if (data.nodes()[i].getContourMask() == 0) {
                continue;
            }
            var n = ESVTContour.decodeNormal(data.contours()[data.nodes()[i].getContourPtr()]);
            n.normalize();
            assertTrue(n.x > 0.98f, "caller normal +x must win, got " + n);
        }
        // Caller normals also make interior voxels surface voxels: with +z on every voxel, leaves inside the block
        // that the gradient leaves without a contour get one. (Before the slab held the surface this showed as more
        // contoured leaves in all; now an interior voxel's box must be inside the slab of its leaf, so the slabs of the
        // leaves that already had one grow, a few of them past the trim threshold, and the total can fall. The leaves
        // that gain a contour are the evidence that the interior voxels count as surface.)
        var everywhere = new ESVTBuilder().buildFromVoxels(block, DEPTH, GRID, up);
        assertEquals(blockData.nodeCount(), everywhere.nodeCount(), "the normals change no node");
        int gained = 0;
        for (int i = 0; i < everywhere.nodes().length; i++) {
            if (everywhere.nodes()[i].getContourMask() != 0 && blockData.nodes()[i].getContourMask() == 0) {
                gained++;
            }
        }
        assertTrue(gained > 0, "caller normals on interior voxels add contoured leaves: " + gained + " leaves gained one, "
                               + contouredLeaves(everywhere) + " contoured against " + contouredLeaves(blockData));
    }

    @Test
    void absentNormalsMatchTheGradientBuild() {
        var nullNormals = new ESVTBuilder().buildFromVoxels(block, DEPTH, GRID, null);
        assertArrayEquals(blockData.contours(), nullNormals.contours());

        var empty = new ArrayList<Vector3f>();
        for (int i = 0; i < block.size(); i++) {
            empty.add(null);
        }
        assertArrayEquals(blockData.contours(), new ESVTBuilder().buildFromVoxels(block, DEPTH, GRID, empty).contours(),
                          "null entries fall back to the gradient voxel by voxel");
    }

    @Test
    void normalsMustRunParallelToVoxels() {
        var tooFew = List.of(new Vector3f(0, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> new ESVTBuilder().buildFromVoxels(block, DEPTH, GRID, tooFew));
    }

    @Test
    void badContourErrorIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new ESVTBuilder(-0.1f));
        assertThrows(IllegalArgumentException.class, () -> new ESVTBuilder(1.1f));
        assertThrows(IllegalArgumentException.class, () -> new ESVTBuilder(Float.NaN));
    }

    @Test
    void emptyVoxelListHasNoContours() {
        assertFalse(new ESVTBuilder().buildFromVoxels(List.of(), DEPTH, GRID).hasContours());
    }
}
