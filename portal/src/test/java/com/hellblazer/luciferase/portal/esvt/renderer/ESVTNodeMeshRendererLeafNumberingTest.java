// SPDX-License-Identifier: AGPL-3.0-only
package com.hellblazer.luciferase.portal.esvt.renderer;

import com.hellblazer.luciferase.esvt.builder.ESVTBuilder;
import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.core.ESVTNodeUnified;
import com.hellblazer.luciferase.esvt.optimization.ESVTCoalescingOptimizer;
import com.hellblazer.luciferase.esvt.traversal.ESVTChildGeometry;
import com.hellblazer.luciferase.geometry.Point3i;
import com.hellblazer.luciferase.lucien.Constants;
import javafx.scene.Group;
import javafx.scene.Node;
import javafx.scene.shape.MeshView;
import javafx.scene.shape.TriangleMesh;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A leaf's voxel coordinates are indexed by its ordinal among the nodes with no children, in node-array order
 * (Luciferase-r8jrw, {@link ESVTData}); the mesh renderer numbered leaves in the order its recursion reached them,
 * which is another order as soon as a block holds an internal child before a leaf child.
 */
class ESVTNodeMeshRendererLeafNumberingTest {

    private static final double WORLD = 400.0;

    private static void collect(Node node, List<MeshView> out) {
        if (node instanceof MeshView mv) {
            out.add(mv);
        } else if (node instanceof Group g) {
            g.getChildren().forEach(c -> collect(c, out));
        }
    }

    private static List<MeshView> meshes(ESVTData data) {
        var group = new ESVTNodeMeshRenderer(data, WORLD).renderLeaves(ESVTNodeMeshRenderer.ColorScheme.SINGLE_COLOR, 1.0);
        var views = new ArrayList<MeshView>();
        collect(group, views);
        return views;
    }

    /** The tetrahedron type whose reference mesh {@code mv} shows. */
    private static int typeOf(MeshView mv) {
        var points = ((TriangleMesh) mv.getMesh()).getPoints();
        for (int type = 0; type < 6; type++) {
            var vertices = Constants.SIMPLEX_STANDARD[type];
            boolean same = true;
            for (int i = 0; i < 4 && same; i++) {
                same = points.get(3 * i) == vertices[i].x && points.get(3 * i + 1) == vertices[i].y
                       && points.get(3 * i + 2) == vertices[i].z;
            }
            if (same) {
                return type;
            }
        }
        throw new AssertionError("no reference mesh matches");
    }

    /**
     * Node 0 is a cube root with two children: slot 0 an internal node (a type 0 root tetrahedron with one leaf, node
     * 3) and slot 1 a leaf (a type 1 root tetrahedron, node 2). In node-array order the leaves are node 2 (ordinal 0)
     * and node 3 (ordinal 1); a recursive walk reaches node 3 first. The voxel of ordinal 0 is (1, 2, 3) and of
     * ordinal 1 is (5, 6, 7): the type 1 leaf must be drawn at (1, 2, 3).
     */
    @Test
    void aLeafIsDrawnAtTheVoxelOfItsOrdinalInNodeOrder() {
        var nodes = new ESVTNodeUnified[4];
        nodes[0] = new ESVTNodeUnified(ESVTNodeUnified.CUBE_ROOT_TYPE);
        nodes[0].setChildMask(0b11);
        nodes[0].setLeafMask(0b10);
        nodes[0].setChildPtr(1);
        nodes[1] = new ESVTNodeUnified((byte) 0);
        nodes[1].setChildMask(0b1);
        nodes[1].setLeafMask(0b1);
        nodes[1].setChildPtr(2);              // its block is node 3
        int grandchildType = ESVTChildGeometry.childType(0, 0);
        nodes[2] = new ESVTNodeUnified((byte) 1);
        nodes[3] = new ESVTNodeUnified((byte) grandchildType);
        assertNotEquals(1, grandchildType, "the two leaves must be told apart by type");
        var data = new ESVTData(nodes, new int[0], new int[0], ESVTNodeUnified.CUBE_ROOT_TYPE, 2, 2, 2, 8,
                                new int[] { 1, 2, 3, 5, 6, 7 });

        var views = meshes(data);

        assertEquals(2, views.size());
        double scale = WORLD / 8;
        for (var mv : views) {
            int type = typeOf(mv);
            if (type == 1) {
                assertEquals(1 * scale - 200, mv.getTranslateX(), 1e-9, "node 2, ordinal 0: x");
                assertEquals(2 * scale - 200, mv.getTranslateY(), 1e-9, "node 2, ordinal 0: y");
                assertEquals(3 * scale - 200, mv.getTranslateZ(), 1e-9, "node 2, ordinal 0: z");
            } else {
                assertEquals(grandchildType, type);
                assertEquals(5 * scale - 200, mv.getTranslateX(), 1e-9, "node 3, ordinal 1: x");
                assertEquals(6 * scale - 200, mv.getTranslateY(), 1e-9, "node 3, ordinal 1: y");
                assertEquals(7 * scale - 200, mv.getTranslateZ(), 1e-9, "node 3, ordinal 1: z");
            }
        }
    }

    /** The node index of every leaf, in the order a recursive walk in slot order reaches them. */
    private static void walkLeaves(ESVTData data, int idx, List<Integer> out) {
        var node = data.nodes()[idx];
        for (int slot = 0; slot < 8; slot++) {
            if ((node.getChildMask() & (1 << slot)) == 0) {
                continue;
            }
            int child = node.getChildIndex(slot, idx, data.farPointers());
            if ((node.getLeafMask() & (1 << slot)) != 0) {
                out.add(child);
            } else {
                walkLeaves(data, child, out);
            }
        }
    }

    /**
     * The builder lays its leaves out so that a recursive walk and the node array reach them in one order, which is why
     * the old numbering looked right on a built tree. An optimizer reorders the nodes and permutes the voxel
     * coordinates with them, and then the two orders differ. The same tree before and after the optimizer has the same
     * leaves in the same walk order, so mesh i of one draw is mesh i of the other and must sit where it sat.
     */
    @Test
    void anOptimizedTreeIsDrawnWhereItsBuilderLayoutIsDrawn() {
        var voxels = new ArrayList<Point3i>();
        for (int x = 9; x < 21; x++) {
            for (int y = 11; y < 19; y++) {
                for (int z = 7; z < 17; z++) {
                    if ((x - 15) * (x - 15) + (y - 15) * (y - 15) + (z - 12) * (z - 12) <= 40) {
                        voxels.add(new Point3i(x, y, z));
                    }
                }
            }
        }
        var built = new ESVTBuilder(ESVTBuilder.NO_CONTOURS).buildFromVoxels(voxels, 5, 32);
        assertTrue(built.hasVoxelCoords());
        var optimized = new ESVTCoalescingOptimizer().optimizeForCoalescing(built);
        assertTrue(optimized.hasVoxelCoords());

        // The two numberings differ on the optimized tree, or this test cannot tell them apart
        var walk = new ArrayList<Integer>();
        walkLeaves(optimized, 0, walk);
        var ordinal = new int[optimized.nodes().length];
        int next = 0;
        for (int i = 0; i < ordinal.length; i++) {
            ordinal[i] = optimized.nodes()[i].getChildMask() == 0 ? next++ : -1;
        }
        int differing = 0;
        for (int i = 0; i < walk.size(); i++) {
            if (ordinal[walk.get(i)] != i) {
                differing++;
            }
        }
        assertTrue(differing > walk.size() / 2, differing + " of " + walk.size() + " leaves are numbered differently");

        var before = meshes(built);
        var after = meshes(optimized);
        assertEquals(built.leafCount(), before.size());
        assertEquals(before.size(), after.size());
        int wrong = 0;
        for (int i = 0; i < before.size(); i++) {
            var a = before.get(i);
            var b = after.get(i);
            if (typeOf(a) != typeOf(b) || Math.abs(a.getTranslateX() - b.getTranslateX()) > 1e-6
                || Math.abs(a.getTranslateY() - b.getTranslateY()) > 1e-6
                || Math.abs(a.getTranslateZ() - b.getTranslateZ()) > 1e-6) {
                wrong++;
            }
        }
        assertEquals(0, wrong, wrong + " of " + before.size() + " leaves moved when the optimizer reordered the nodes");
    }
}
