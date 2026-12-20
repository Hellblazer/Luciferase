// SPDX-License-Identifier: AGPL-3.0-only
package com.hellblazer.luciferase.portal.esvt.renderer;

import com.hellblazer.luciferase.esvt.builder.ESVTBuilder;
import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.core.ESVTNodeUnified;
import com.hellblazer.luciferase.esvt.traversal.ESVTChildGeometry;
import com.hellblazer.luciferase.geometry.Point3i;
import javafx.scene.Group;
import javafx.scene.Node;
import javafx.scene.shape.MeshView;
import javafx.scene.shape.TriangleMesh;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The mesh renderer draws the tetrahedra the readers hit (Luciferase-r8jrw). It had a cube-root walk but placed every
 * child below the root with hard-coded offsets per Bey number, which put most of them elsewhere. A voxel-built tree
 * with its voxel coordinates removed makes the renderer use the positions it computes from the tree, which is the
 * path under test.
 */
class ESVTNodeMeshRendererCubeRootTest {

    private static final int GRID = 32;
    private static final int DEPTH = 4;
    private static final double WORLD = 400.0;

    private static List<Point3i> block() {
        var voxels = new ArrayList<Point3i>();
        for (int x = 9; x < 21; x++) {
            for (int y = 11; y < 19; y++) {
                for (int z = 7; z < 17; z++) {
                    voxels.add(new Point3i(x, y, z));
                }
            }
        }
        return voxels;
    }

    private static ESVTData withoutVoxelCoordinates(ESVTData d) {
        return new ESVTData(d.nodes(), d.contours(), d.farPointers(), d.rootType(), d.maxDepth(), d.leafCount(),
                            d.internalCount(), 0, new int[0]);
    }

    /** The leaf tetrahedra the readers see, by the readers' own arithmetic, as sorted vertex keys in the unit cube. */
    private static List<String> readerLeaves(ESVTData data) {
        var out = new ArrayList<String>();
        walk(data, 0, ESVTNodeUnified.CUBE_ROOT_TYPE, new float[12], out);
        return out;
    }

    private static void walk(ESVTData data, int idx, int type, float[] verts, List<String> out) {
        var node = data.nodes()[idx];
        for (int pos = 0; pos < 8; pos++) {
            if ((node.getChildMask() & (1 << pos)) == 0) {
                continue;
            }
            var childVerts = new float[12];
            ESVTChildGeometry.childVertices(verts, pos, type, childVerts);
            int childType = ESVTChildGeometry.childType(type, pos);
            if ((node.getLeafMask() & (1 << pos)) != 0) {
                out.add(key(childVerts));
            } else {
                walk(data, node.getChildIndex(pos, idx, data.farPointers()), childType, childVerts, out);
            }
        }
    }

    private static String key(float[] v) {
        var points = new String[4];
        for (int i = 0; i < 4; i++) {
            points[i] = String.format("%.4f,%.4f,%.4f", v[3 * i], v[3 * i + 1], v[3 * i + 2]);
        }
        Arrays.sort(points);
        return String.join("|", points);
    }

    private static void collect(Node node, List<MeshView> out) {
        if (node instanceof MeshView mv) {
            out.add(mv);
        } else if (node instanceof Group g) {
            g.getChildren().forEach(c -> collect(c, out));
        }
    }

    /** A mesh view's four vertices in the unit cube, from its mesh points, scale and translation. */
    private static float[] unitVertices(MeshView mv, double treeSize) {
        var points = ((TriangleMesh) mv.getMesh()).getPoints();
        // worldScale = WORLD / treeSize, offset = -WORLD / 2: world = origin * worldScale + offset
        var v = new float[12];
        for (int i = 0; i < 4; i++) {
            double wx = points.get(3 * i) * mv.getScaleX() + mv.getTranslateX();
            double wy = points.get(3 * i + 1) * mv.getScaleY() + mv.getTranslateY();
            double wz = points.get(3 * i + 2) * mv.getScaleZ() + mv.getTranslateZ();
            v[3 * i] = (float) ((wx + WORLD / 2) / WORLD);
            v[3 * i + 1] = (float) ((wy + WORLD / 2) / WORLD);
            v[3 * i + 2] = (float) ((wz + WORLD / 2) / WORLD);
        }
        return v;
    }

    private static boolean inside(float[] v, float px, float py, float pz) {
        // barycentric coordinates from the four vertices
        double ax = v[3] - v[0], ay = v[4] - v[1], az = v[5] - v[2];
        double bx = v[6] - v[0], by = v[7] - v[1], bz = v[8] - v[2];
        double cx = v[9] - v[0], cy = v[10] - v[1], cz = v[11] - v[2];
        double dx = px - v[0], dy = py - v[1], dz = pz - v[2];
        double bcx = by * cz - bz * cy, bcy = bz * cx - bx * cz, bcz = bx * cy - by * cx;
        double det = ax * bcx + ay * bcy + az * bcz;
        double l1 = (dx * bcx + dy * bcy + dz * bcz) / det;
        double l2 = (ax * (dy * cz - dz * cy) + ay * (dz * cx - dx * cz) + az * (dx * cy - dy * cx)) / det;
        double l3 = (ax * (by * dz - bz * dy) + ay * (bz * dx - bx * dz) + az * (bx * dy - by * dx)) / det;
        double l0 = 1 - l1 - l2 - l3;
        double slack = -1e-3;
        return l0 >= slack && l1 >= slack && l2 >= slack && l3 >= slack;
    }

    @Test
    void theMeshesAreTheTetrahedraTheReadersHit() {
        var voxels = block();
        var built = new ESVTBuilder(ESVTBuilder.NO_CONTOURS).buildFromVoxels(voxels, DEPTH, GRID);
        assertEquals(ESVTNodeUnified.CUBE_ROOT_TYPE, built.rootType());
        var data = withoutVoxelCoordinates(built);
        assertFalse(data.hasVoxelCoords());

        var group = new ESVTNodeMeshRenderer(data, WORLD).renderLeaves(ESVTNodeMeshRenderer.ColorScheme.SINGLE_COLOR, 1.0);
        var views = new ArrayList<MeshView>();
        collect(group, views);
        assertEquals(data.leafCount(), views.size(), "one mesh for each leaf");

        var drawn = new ArrayList<String>();
        for (var mv : views) {
            drawn.add(key(unitVertices(mv, 1 << DEPTH)));
        }
        var expected = readerLeaves(data);
        assertEquals(data.leafCount(), expected.size());
        java.util.Collections.sort(drawn);
        java.util.Collections.sort(expected);
        var missing = new ArrayList<>(expected);
        drawn.forEach(missing::remove);
        var extra = new ArrayList<>(drawn);
        expected.forEach(extra::remove);
        assertTrue(missing.isEmpty() && extra.isEmpty(),
                   "reader tetrahedra not drawn: " + missing.size() + " " + missing.stream().limit(2).toList()
                   + "; drawn but not in the reader: " + extra.size() + " " + extra.stream().limit(2).toList());

        // Independent of the readers' arithmetic: every voxel lies inside a drawn tetrahedron
        var frame = ESVTBuilder.voxelFrame(voxels, GRID);
        var meshes = new ArrayList<float[]>();
        for (var mv : views) {
            meshes.add(unitVertices(mv, 1 << DEPTH));
        }
        int outside = 0;
        for (var voxel : voxels) {
            float[] c = frame.toUnitCube(voxel);
            boolean found = false;
            for (var m : meshes) {
                if (inside(m, c[0], c[1], c[2])) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                outside++;
            }
        }
        assertEquals(0, outside, "voxels outside every drawn tetrahedron, of " + voxels.size());
    }
}
