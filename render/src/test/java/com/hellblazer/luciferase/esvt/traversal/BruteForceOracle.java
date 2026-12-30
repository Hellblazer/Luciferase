// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.traversal;

import com.hellblazer.luciferase.esvt.core.ESVTContour;
import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.core.ESVTNodeUnified;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The first leaf a ray meets, by brute force over the leaf tetrahedra of a tree, in double precision.
 * <p>
 * A tetrahedron is taken as the closed intersection of four half-spaces and the ray is clipped against them one by one
 * (Cyrus-Beck), skipping leaves whose bounding box the ray misses: no triangle test, no determinant threshold, no
 * barycentric slack, no traversal order and no clamp of the direction, so it shares no intersection code with the
 * readers. What it does share is the data they read: the node masks, child pointers and tet types, and the vertices of
 * {@link ESVTChildGeometry}. A wrong vertex there is invisible to it.
 * <p>
 * The vertices are dyadic and the ray's origin and direction are floats, so the face normals, the dot products with them
 * and the test for a parallel face are exact in double; each crossing distance has the one rounding of its division.
 * <p>
 * A leaf with a clip slab (a contour the builder stamped) is cut to it: the ray's part inside the tetrahedron is cut to
 * the part inside the slab, and the hit is at the slab's centre plane held to what is left, which is what the readers
 * state they do. The builder writes the same contour for all four faces, so the first one is taken.
 */
public final class BruteForceOracle {

    private static final int BLOCKS = 16;
    private static final int[][] FACES = { { 1, 2, 3, 0 }, { 0, 2, 3, 1 }, { 0, 1, 3, 2 }, { 0, 1, 2, 3 } };

    /**
     * Outward normal, a point on the face and the normal's length, per face; the leaf's box and its corners; where the
     * tree keeps it (parent node and child slot); and its clip slab, {@code n . p} from {@code slab[3]} to
     * {@code slab[4]} with the centre {@code slab[5]} and the normal in the first three, or null.
     */
    private record Leaf(double[] normals, double[] points, double[] lengths, double[] low, double[] high,
                        float[] corners, int node, int slot, double[] slab) {
    }

    private static final class Block {
        final List<Leaf> leaves = new ArrayList<>();
        final double[]   low    = { 9, 9, 9 };
        final double[]   high   = { -9, -9, -9 };
    }

    private final List<Block> blocks;
    private final List<Leaf>  all;

    private BruteForceOracle(List<Leaf> leaves) {
        var byCell = new HashMap<Integer, Block>();
        for (var leaf : leaves) {
            int cell = 0;
            for (int axis = 0; axis < 3; axis++) {
                cell = cell * BLOCKS + Math.min(BLOCKS - 1, (int) (leaf.low()[axis] * BLOCKS));
            }
            var block = byCell.computeIfAbsent(cell, k -> new Block());
            block.leaves.add(leaf);
            for (int axis = 0; axis < 3; axis++) {
                block.low[axis] = Math.min(block.low[axis], leaf.low()[axis]);
                block.high[axis] = Math.max(block.high[axis], leaf.high()[axis]);
            }
        }
        this.blocks = new ArrayList<>(byCell.values());
        this.all = leaves;
    }

    public static BruteForceOracle of(ESVTData data) {
        var leaves = new ArrayList<Leaf>();
        var root = data.nodes()[0];
        // a cube root's children do not read its vertices; an older single root tetrahedron's do
        var vertices = new float[12];
        if (root.getTetType() != ESVTChildGeometry.CUBE_ROOT) {
            ESVTChildGeometry.rootVertices(root.getTetType(), vertices);
        }
        collect(data, 0, vertices, root.getTetType(), leaves);
        return new BruteForceOracle(leaves);
    }

    private static void collect(ESVTData data, int index, float[] vertices, int type, List<Leaf> into) {
        var node = data.nodes()[index];
        for (int slot = 0; slot < 8; slot++) {
            if (!node.hasChild(slot)) {
                continue;
            }
            var child = new float[12];
            ESVTChildGeometry.childVertices(vertices, slot, type, child);
            if (node.isChildLeaf(slot)) {
                var at = node.getChildIndex(slot, index, data.farPointers());
                var descriptor = data.hasContours() && at >= 0 && at < data.nodes().length ? data.nodes()[at] : null;
                into.add(leaf(child, index, slot, slab(descriptor, data.contours(), child)));
            } else {
                int at = node.getChildIndex(slot, index, data.farPointers());
                collect(data, at, child, data.nodes()[at].getTetType(), into);
            }
        }
    }

    private static double[] slab(ESVTNodeUnified leaf, int[] contours, float[] v) {
        if (leaf == null || !leaf.hasContour() || !leaf.hasContourClip()) {
            return null;
        }
        int contour = contours[leaf.getContourPtr()];
        if (contour == 0) {
            return null;
        }
        var normal = ESVTContour.decodeNormal(contour);
        var posThick = ESVTContour.decodePosThick(contour);
        double size = 0;
        var anchor = new double[] { 9, 9, 9 };
        for (int i = 0; i < 4; i++) {
            for (int axis = 0; axis < 3; axis++) {
                anchor[axis] = Math.min(anchor[axis], v[3 * i + axis]);
            }
        }
        for (int i = 0; i < 4; i++) {
            size = Math.max(size, v[3 * i] - anchor[0]);
        }
        double at = normal.x * anchor[0] + normal.y * anchor[1] + normal.z * anchor[2];
        double centre = at + posThick[0] * size, half = posThick[1] * size * 0.5;
        return new double[] { normal.x, normal.y, normal.z, centre - half, centre + half, centre };
    }

    private static Leaf leaf(float[] v, int node, int slot, double[] slab) {
        var normals = new double[12];
        var points = new double[12];
        var lengths = new double[4];
        for (int face = 0; face < 4; face++) {
            var f = FACES[face];
            int a = 3 * f[0], b = 3 * f[1], c = 3 * f[2], opposite = 3 * f[3];
            double ux = (double) v[b] - v[a], uy = (double) v[b + 1] - v[a + 1], uz = (double) v[b + 2] - v[a + 2];
            double wx = (double) v[c] - v[a], wy = (double) v[c + 1] - v[a + 1], wz = (double) v[c + 2] - v[a + 2];
            double nx = uy * wz - uz * wy, ny = uz * wx - ux * wz, nz = ux * wy - uy * wx;
            double side = nx * ((double) v[opposite] - v[a]) + ny * ((double) v[opposite + 1] - v[a + 1])
                          + nz * ((double) v[opposite + 2] - v[a + 2]);
            double out = side > 0 ? -1 : 1;
            normals[3 * face] = out * nx;
            normals[3 * face + 1] = out * ny;
            normals[3 * face + 2] = out * nz;
            points[3 * face] = v[a];
            points[3 * face + 1] = v[a + 1];
            points[3 * face + 2] = v[a + 2];
            lengths[face] = Math.sqrt(nx * nx + ny * ny + nz * nz);
        }
        var low = new double[] { 9, 9, 9 };
        var high = new double[] { -9, -9, -9 };
        for (int i = 0; i < 4; i++) {
            for (int axis = 0; axis < 3; axis++) {
                low[axis] = Math.min(low[axis], v[3 * i + axis]);
                high[axis] = Math.max(high[axis], v[3 * i + axis]);
            }
        }
        return new Leaf(normals, points, lengths, low, high, v, node, slot, slab);
    }

    public int leafCount() {
        return all.size();
    }

    /** One of the four vertices of a leaf; the leaves are in the order the tree is walked, the same every run. */
    public float[] vertex(int leaf, int corner) {
        var v = all.get(leaf).corners();
        return new float[] { v[3 * corner], v[3 * corner + 1], v[3 * corner + 2] };
    }

    /** A leaf's clip slab, {@code n . p} from [3] to [4] with centre [5] and the normal in [0..2], or null. */
    public double[] slab(int leaf) {
        var slab = all.get(leaf).slab();
        return slab == null ? null : slab.clone();
    }

    /**
     * The distance at which the ray first meets a leaf, or +infinity. A contact behind the origin, or only at it, is
     * none; a ray that starts inside a leaf meets it at 0.
     *
     * @param ray      origin and direction, six floats, the direction as given
     * @param grow     move every face out by this distance (negative: in)
     * @param minChord count only a contact longer than this; negative counts a touch at a point
     */
    public double first(float[] ray, double grow, double minChord) {
        double margin = 16 * Math.abs(grow) + 1e-12;
        double best = Double.POSITIVE_INFINITY;
        for (var block : blocks) {
            if (!meetsBox(ray, block.low, block.high, margin, best)) {
                continue;
            }
            for (var leaf : block.leaves) {
                if (meetsBox(ray, leaf.low(), leaf.high(), margin, best)) {
                    best = Math.min(best, clip(ray, leaf, grow, minChord));
                }
            }
        }
        return best;
    }

    /**
     * Whether the leaf in child slot {@code slot} of node {@code node} has the point at distance {@code t} in it, faces
     * moved out by {@code grow}, and, when {@code face} is 0 to 3, on the plane of that face (face i is opposite corner i)
     * to within {@code grow}. False when the tree has no such leaf.
     */
    public boolean leafHolds(float[] ray, double t, int node, int slot, int face, double grow) {
        var at = new double[] { ray[0] + t * ray[3], ray[1] + t * ray[4], ray[2] + t * ray[5] };
        for (var leaf : all) {
            if (leaf.node() != node || leaf.slot() != slot) {
                continue;
            }
            if (!inside(at, leaf, grow)) {
                return false;
            }
            if (face < 0) {
                return true;
            }
            var n = leaf.normals();
            var p = leaf.points();
            int i = 3 * face;
            double height = n[i] * (at[0] - p[i]) + n[i + 1] * (at[1] - p[i + 1]) + n[i + 2] * (at[2] - p[i + 2]);
            return Math.abs(height) <= grow * leaf.lengths()[face];
        }
        return false;
    }

    /** Whether the point at distance {@code t} along the ray is in a leaf whose faces are moved out by {@code grow}. */
    public boolean holds(float[] ray, double t, double grow) {
        var at = new double[] { ray[0] + t * ray[3], ray[1] + t * ray[4], ray[2] + t * ray[5] };
        double margin = 16 * Math.abs(grow) + 1e-12;
        for (var leaf : all) {
            if (within(at, leaf.low(), leaf.high(), margin) && inside(at, leaf, grow)) {
                return true;
            }
        }
        return false;
    }

    private static boolean within(double[] at, double[] low, double[] high, double margin) {
        for (int axis = 0; axis < 3; axis++) {
            if (at[axis] < low[axis] - margin || at[axis] > high[axis] + margin) {
                return false;
            }
        }
        return true;
    }

    private static boolean inside(double[] at, Leaf leaf, double grow) {
        var n = leaf.normals();
        var p = leaf.points();
        for (int face = 0; face < 4; face++) {
            int i = 3 * face;
            if (n[i] * (at[0] - p[i]) + n[i + 1] * (at[1] - p[i + 1]) + n[i + 2] * (at[2] - p[i + 2])
                > grow * leaf.lengths()[face]) {
                return false;
            }
        }
        var slab = leaf.slab();
        if (slab != null) {
            double height = slab[0] * at[0] + slab[1] * at[1] + slab[2] * at[2];
            double length = Math.sqrt(slab[0] * slab[0] + slab[1] * slab[1] + slab[2] * slab[2]);
            return height >= slab[3] - grow * length && height <= slab[4] + grow * length;
        }
        return true;
    }

    private static boolean meetsBox(float[] ray, double[] low, double[] high, double margin, double before) {
        double from = 0, to = before;
        for (int axis = 0; axis < 3; axis++) {
            double o = ray[axis], d = ray[3 + axis];
            double lo = low[axis] - margin, hi = high[axis] + margin;
            if (d == 0) {
                if (o < lo || o > hi) {
                    return false;
                }
            } else {
                double a = (lo - o) / d, b = (hi - o) / d;
                from = Math.max(from, Math.min(a, b));
                to = Math.min(to, Math.max(a, b));
            }
        }
        return from <= to;
    }

    private static double clip(float[] ray, Leaf leaf, double grow, double minChord) {
        double from = 0, to = Double.POSITIVE_INFINITY;
        var n = leaf.normals();
        var p = leaf.points();
        for (int face = 0; face < 4; face++) {
            int at = 3 * face;
            double height = n[at] * (ray[0] - p[at]) + n[at + 1] * (ray[1] - p[at + 1])
                            + n[at + 2] * (ray[2] - p[at + 2]) - grow * leaf.lengths()[face];
            double slope = n[at] * ray[3] + n[at + 1] * ray[4] + n[at + 2] * ray[5];
            if (slope == 0) {
                if (height > 0) {
                    return Double.POSITIVE_INFINITY;
                }
            } else if (slope > 0) {
                to = Math.min(to, -height / slope);
            } else {
                from = Math.max(from, -height / slope);
            }
        }
        var slab = leaf.slab();
        if (slab == null) {
            return from <= to && to > 0 && to - from > minChord ? from : Double.POSITIVE_INFINITY;
        }
        double origin = slab[0] * ray[0] + slab[1] * ray[1] + slab[2] * ray[2];
        double slope = slab[0] * ray[3] + slab[1] * ray[4] + slab[2] * ray[5];
        double length = Math.sqrt(slab[0] * slab[0] + slab[1] * slab[1] + slab[2] * slab[2]);
        double below = slab[3] - grow * length, above = slab[4] + grow * length;
        double centre = from;
        if (slope == 0) {
            if (origin < below || origin > above) {
                return Double.POSITIVE_INFINITY;
            }
        } else {
            double one = (below - origin) / slope, other = (above - origin) / slope;
            from = Math.max(from, Math.min(one, other));
            to = Math.min(to, Math.max(one, other));
            centre = (slab[5] - origin) / slope;
        }
        if (!(from <= to && to > 0 && to - from > minChord)) {
            return Double.POSITIVE_INFINITY;
        }
        return Math.max(from, Math.min(to, centre));
    }
}
