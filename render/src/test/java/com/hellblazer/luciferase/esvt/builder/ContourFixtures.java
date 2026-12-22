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
import com.hellblazer.luciferase.esvt.core.ESVTNodeUnified;
import com.hellblazer.luciferase.esvt.traversal.ESVTChildGeometry;
import com.hellblazer.luciferase.geometry.Point3i;
import com.hellblazer.luciferase.lucien.tetree.Tet;

import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Shapes and coordinate helpers shared by the ESVT contour tests (Luciferase-r8jrw).
 *
 * <p>{@link #scale()} and {@link #offset()} reproduce the voxel to tetree transform of
 * {@code ESVTBuilder.buildFromVoxels(voxels, depth, gridResolution)} for an explicit grid resolution, so a test can
 * place an analytic surface in the same unit cube the traversal reads.
 */
public final class ContourFixtures {

    /** Tetree coordinates are integers below 2^21; the traversal reads the unit cube. */
    public static final float COORDINATE_RANGE = 1 << 21;

    private final int grid;
    private final float scale;
    private final float offset;

    public ContourFixtures(int gridResolution) {
        this.grid = gridResolution;
        // Same float arithmetic as ESVTBuilder.buildFromVoxels with an explicit grid resolution
        int tetreeMaxCoord = (1 << 21) - 1;
        float targetMin = tetreeMaxCoord * 0.1f;
        float targetMax = tetreeMaxCoord * 0.9f;
        float targetRange = targetMax - targetMin;
        float maxRange = gridResolution;
        this.scale = targetRange / maxRange;
        float off = targetMin - 0 * scale;
        off += (targetRange - maxRange * scale) / 2.0f;
        this.offset = off;
    }

    public int grid() {
        return grid;
    }

    /** Voxel spacing in tetree coordinates. */
    public float scale() {
        return scale;
    }

    /** Voxel to tetree translation (the same on every axis for an explicit grid). */
    public float offset() {
        return offset;
    }

    /** Voxel spacing in the unit cube. */
    public float spacing() {
        return scale / COORDINATE_RANGE;
    }

    /** One coordinate of a voxel's mapped point, the low corner of its box, in the unit cube. */
    public float unit(int voxelCoordinate) {
        return (voxelCoordinate * scale + offset) / COORDINATE_RANGE;
    }

    /** One coordinate of a voxel's centre in the unit cube: its box runs from {@link #unit} for one spacing. */
    public float centre(int voxelCoordinate) {
        return ((voxelCoordinate + 0.5f) * scale + offset) / COORDINATE_RANGE;
    }

    /** The leaf tetrahedron the voxel's mapped point (its low corner) falls in, at {@code level}. */
    public Tet tetOf(Point3i voxel, int level) {
        return Tet.locatePointS0Tree(voxel.x * scale + offset, voxel.y * scale + offset, voxel.z * scale + offset,
                                     (byte) level);
    }

    /**
     * The leaf tetrahedra of {@code level} that meet at least one voxel box, found with lucien's own {@link Tet}
     * geometry (not the builder's Bey subdivision): for each voxel, every cell its box reaches and each of the six
     * types in the cell. The key is "x,y,z,level,type".
     */
    public Map<String, Tet> leavesMeeting(List<Point3i> voxels, int level) {
        double h = 1 << (21 - level);
        var leaves = new HashMap<String, Tet>();
        for (var v : voxels) {
            double lo = v.x * scale + offset, hi = (v.x + 1) * scale + offset;
            double[] lows = {v.x * scale + offset, v.y * scale + offset, v.z * scale + offset};
            double[] highs = {(v.x + 1) * scale + offset, (v.y + 1) * scale + offset, (v.z + 1) * scale + offset};
            int[] c0 = new int[3], c1 = new int[3];
            for (int a = 0; a < 3; a++) {
                c0[a] = (int) Math.max(0, Math.floor(lows[a] / h));
                c1[a] = (int) Math.floor(highs[a] / h);
            }
            for (int cz = c0[2]; cz <= c1[2]; cz++) {
                for (int cy = c0[1]; cy <= c1[1]; cy++) {
                    for (int cx = c0[0]; cx <= c1[0]; cx++) {
                        for (int type = 0; type < 6; type++) {
                            var tet = new Tet((int) (cx * h), (int) (cy * h), (int) (cz * h), (byte) level, (byte) type);
                            var key = key(tet);
                            if (leaves.containsKey(key)) {
                                continue;
                            }
                            var c = tet.coordinates();
                            var verts = new double[12];
                            for (int i = 0; i < 4; i++) {
                                verts[3 * i] = c[i].x;
                                verts[3 * i + 1] = c[i].y;
                                verts[3 * i + 2] = c[i].z;
                            }
                            if (ESVTVoxelOverlap.overlaps(verts, lows[0], lows[1], lows[2], highs[0], highs[1],
                                                          highs[2])) {
                                leaves.put(key, tet);
                            }
                        }
                    }
                }
            }
        }
        return leaves;
    }

    /** The four vertices of {@code tet} in the unit cube, as the producer takes them: float[12]. */
    public static float[] verts(Tet tet) {
        var v = new float[12];
        var c = tet.coordinates();
        for (int i = 0; i < 4; i++) {
            v[3 * i] = c[i].x / COORDINATE_RANGE;
            v[3 * i + 1] = c[i].y / COORDINATE_RANGE;
            v[3 * i + 2] = c[i].z / COORDINATE_RANGE;
        }
        return v;
    }

    /** The anchor of the cell of {@code tet} in the unit cube. */
    public static float[] cell(Tet tet) {
        return new float[] { tet.x / COORDINATE_RANGE, tet.y / COORDINATE_RANGE, tet.z / COORDINATE_RANGE };
    }

    /** What the readers draw for each node: vertices per node index, types, and the leaf node indices in order. */
    public record Drawn(float[][] verts, byte[] types, List<Integer> leafNodes) {}

    /** Rebuild every node's tetrahedron from node 0 as ESVTTraversal does, and check each stored type on the way. */
    public static Drawn reconstruct(ESVTData data) {
        var nodes = data.nodes();
        var verts = new float[nodes.length][];
        var types = new byte[nodes.length];
        var leaves = new ArrayList<Integer>();
        org.junit.jupiter.api.Assertions.assertEquals(ESVTNodeUnified.CUBE_ROOT_TYPE, nodes[0].getTetType(),
                                                      "node 0 is the cube root");
        verts[0] = new float[12];
        types[0] = ESVTNodeUnified.CUBE_ROOT_TYPE;
        var work = new java.util.ArrayDeque<Integer>();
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
                org.junit.jupiter.api.Assertions.assertEquals(types[child], nodes[child].getTetType(),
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

    /** The lucien tetrahedron a drawn node is: its anchor is the componentwise minimum, its edge the cube edge. */
    public static Tet tetOfDrawn(float[] v, byte type) {
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, minZ = Float.MAX_VALUE, maxX = -Float.MAX_VALUE;
        for (int i = 0; i < 4; i++) {
            minX = Math.min(minX, v[3 * i]);
            minY = Math.min(minY, v[3 * i + 1]);
            minZ = Math.min(minZ, v[3 * i + 2]);
            maxX = Math.max(maxX, v[3 * i]);
        }
        int edge = Math.round((maxX - minX) * COORDINATE_RANGE);
        int level = 21 - Integer.numberOfTrailingZeros(edge);
        return new Tet(Math.round(minX * COORDINATE_RANGE), Math.round(minY * COORDINATE_RANGE),
                       Math.round(minZ * COORDINATE_RANGE), (byte) level, type);
    }

    /** A leaf tetrahedron and the indices of the voxels whose boxes meet it. */
    public record Group(Tet tet, List<Integer> indices) {
        public int[] indexArray() {
            return indices.stream().mapToInt(Integer::intValue).toArray();
        }
    }

    /** The leaves of {@code level} that meet a voxel box, each with the voxels that meet it; the key is "x,y,z,level,type". */
    public Map<String, Group> groupMeeting(List<Point3i> voxels, int level) {
        var leaves = leavesMeeting(voxels, level);
        var groups = new HashMap<String, Group>();
        for (var e : leaves.entrySet()) {
            groups.put(e.getKey(), new Group(e.getValue(), new ArrayList<>()));
        }
        int cellSize = 1 << (21 - level);
        var byCell = new HashMap<Long, List<Group>>();
        for (var g : groups.values()) {
            var t = g.tet();
            long cell = ((long) (t.x / cellSize) << 40) | ((long) (t.y / cellSize) << 20) | (t.z / cellSize);
            byCell.computeIfAbsent(cell, k -> new ArrayList<>()).add(g);
        }
        for (int i = 0; i < voxels.size(); i++) {
            var v = voxels.get(i);
            double[] lows = {v.x * scale + offset, v.y * scale + offset, v.z * scale + offset};
            double[] highs = {(v.x + 1) * scale + offset, (v.y + 1) * scale + offset, (v.z + 1) * scale + offset};
            int[] c0 = new int[3], c1 = new int[3];
            for (int a = 0; a < 3; a++) {
                c0[a] = Math.max(0, (int) Math.floor(lows[a] / cellSize));
                c1[a] = (int) Math.floor(highs[a] / cellSize);
            }
            for (int cx = c0[0]; cx <= c1[0]; cx++) {
                for (int cy = c0[1]; cy <= c1[1]; cy++) {
                    for (int cz = c0[2]; cz <= c1[2]; cz++) {
                        var inCell = byCell.get(((long) cx << 40) | ((long) cy << 20) | cz);
                        if (inCell == null) {
                            continue;
                        }
                        for (var g : inCell) {
                            var c = g.tet().coordinates();
                            var verts = new double[12];
                            for (int k = 0; k < 4; k++) {
                                verts[3 * k] = c[k].x;
                                verts[3 * k + 1] = c[k].y;
                                verts[3 * k + 2] = c[k].z;
                            }
                            if (ESVTVoxelOverlap.overlaps(verts, lows[0], lows[1], lows[2], highs[0], highs[1],
                                                          highs[2])) {
                                g.indices().add(i);
                            }
                        }
                    }
                }
            }
        }
        return groups;
    }

    public static String key(Tet tet) {
        return tet.x + "," + tet.y + "," + tet.z + "," + tet.l() + "," + tet.type();
    }

    /** All voxels of the box [x0,x1) x [y0,y1) x [z0,z1). */
    public static List<Point3i> block(int x0, int x1, int y0, int y1, int z0, int z1) {
        var voxels = new ArrayList<Point3i>();
        for (int z = z0; z < z1; z++) {
            for (int y = y0; y < y1; y++) {
                for (int x = x0; x < x1; x++) {
                    voxels.add(new Point3i(x, y, z));
                }
            }
        }
        return voxels;
    }

    /** All voxels whose centre lies within {@code radius} voxels of (cx, cy, cz). */
    public static List<Point3i> sphere(int cx, int cy, int cz, float radius) {
        var voxels = new ArrayList<Point3i>();
        int r = (int) Math.ceil(radius);
        for (int z = cz - r; z <= cz + r; z++) {
            for (int y = cy - r; y <= cy + r; y++) {
                for (int x = cx - r; x <= cx + r; x++) {
                    float dx = x - cx, dy = y - cy, dz = z - cz;
                    if (dx * dx + dy * dy + dz * dz <= radius * radius) {
                        voxels.add(new Point3i(x, y, z));
                    }
                }
            }
        }
        return voxels;
    }

    /**
     * Decode a contour into the plane it describes in the unit cube: the direction of its decoded normal and the
     * offset {@code n . x} of the plane (the centre of the slab) for the tetrahedron {@code tet}.
     *
     * @return {nx, ny, nz, offset}
     */
    public static float[] plane(int contour, Tet tet) {
        var decoded = ESVTContour.decodeNormal(contour);
        float magnitude = decoded.length();
        var n = new Vector3f(decoded);
        n.scale(1.0f / magnitude);
        float h = tet.length() / COORDINATE_RANGE;
        float pos = ESVTContour.decodePosThick(contour)[0];
        float anchorDot = n.x * (tet.x / COORDINATE_RANGE) + n.y * (tet.y / COORDINATE_RANGE)
                          + n.z * (tet.z / COORDINATE_RANGE);
        return new float[] { n.x, n.y, n.z, anchorDot + pos / magnitude * h };
    }

    /** The height z at which {@code plane} (from {@link #plane}) passes over the point (x, y). */
    public static float heightAt(float[] plane, float x, float y) {
        return (plane[3] - plane[0] * x - plane[1] * y) / plane[2];
    }

    /** The width of the slab of {@code contour}, as a distance in the unit cube, for the tetrahedron {@code tet}. */
    public static float slabWidth(int contour, Tet tet) {
        float magnitude = ESVTContour.decodeNormal(contour).length();
        float h = tet.length() / COORDINATE_RANGE;
        return ESVTContour.decodePosThick(contour)[1] / magnitude * h;
    }

    // ---- hand-built structure: a type-0 root with one leaf child ----

    /** A type-0 root holding one leaf child at Morton index {@code morton}; {@code contour} 0 means no contour. */
    public static ESVTData leafWithContour(int morton, int contour) {
        var root = new ESVTNodeUnified((byte) 0);
        root.setChildMask(1 << morton);
        root.setLeafMask(1 << morton);
        root.setChildPtr(1);
        var leaf = new ESVTNodeUnified(root.getChildType(morton));
        int[] contours = new int[0];
        if (contour != 0) {
            contours = new int[] { contour, contour, contour, contour };
            leaf.setContourMask(0xF);
            leaf.setContourPtr(0);
            leaf.setContourClip(true);
        }
        return new ESVTData(new ESVTNodeUnified[] { root, leaf }, contours, 0, 2, 1, 1);
    }

    /**
     * The tree as an earlier builder wrote it: the same nodes and contours, with no contour clip stamp on any node.
     * The readers do not clip such a tree (Luciferase-r8jrw).
     */
    public static ESVTData withoutClipStamp(ESVTData data) {
        var nodes = new ESVTNodeUnified[data.nodes().length];
        for (int i = 0; i < nodes.length; i++) {
            nodes[i] = new ESVTNodeUnified(data.nodes()[i].getChildDescriptor(), data.nodes()[i].getContourDescriptor());
            nodes[i].setContourClip(false);
        }
        return new ESVTData(nodes, data.contours(), data.farPointers(), data.rootType(), data.maxDepth(),
                            data.leafCount(), data.internalCount(), data.gridResolution(), data.leafVoxelCoords());
    }

    /** The leaf of {@link #leafWithContour}: four vertices as float[12] (v0.xyz ... v3.xyz). */
    public static float[] leafVertices(int morton) {
        var rootVerts = new float[12];
        ESVTChildGeometry.rootVertices(0, rootVerts);
        var verts = new float[12];
        ESVTChildGeometry.childVertices(rootVerts, morton, 0, verts);
        return verts;
    }

    /** The componentwise minimum of the four vertices: the leaf's anchor. */
    public static float[] anchor(float[] verts) {
        var a = new float[] { Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE };
        for (int v = 0; v < 4; v++) {
            for (int k = 0; k < 3; k++) {
                a[k] = Math.min(a[k], verts[3 * v + k]);
            }
        }
        return a;
    }

    /** The leaf's size: the extent of its first axis, which is the cube edge. */
    public static float size(float[] verts) {
        float lo = Float.MAX_VALUE, hi = -Float.MAX_VALUE;
        for (int v = 0; v < 4; v++) {
            lo = Math.min(lo, verts[3 * v]);
            hi = Math.max(hi, verts[3 * v]);
        }
        return hi - lo;
    }

    public static float[] centroid(float[] verts) {
        var c = new float[3];
        for (int v = 0; v < 4; v++) {
            for (int k = 0; k < 3; k++) {
                c[k] += verts[3 * v + k] / 4;
            }
        }
        return c;
    }

    /** Smallest barycentric coordinate of {@code p} in the tetrahedron: positive inside, negative outside. */
    public static double minBarycentric(float[] verts, float[] p) {
        return minBarycentric(verts, new double[] { p[0], p[1], p[2] });
    }

    /** As above, for a point in doubles: a point on a face of a leaf is not pushed off it by float rounding. */
    public static double minBarycentric(float[] verts, double[] p) {
        double total = signedVolume(verts, -1, p);
        double min = Double.MAX_VALUE;
        for (int i = 0; i < 4; i++) {
            min = Math.min(min, signedVolume(verts, i, p) / total);
        }
        return min;
    }

    private static double signedVolume(float[] verts, int replaced, double[] p) {
        var v = new double[4][3];
        for (int i = 0; i < 4; i++) {
            for (int k = 0; k < 3; k++) {
                v[i][k] = i == replaced ? p[k] : verts[3 * i + k];
            }
        }
        double ax = v[1][0] - v[0][0], ay = v[1][1] - v[0][1], az = v[1][2] - v[0][2];
        double bx = v[2][0] - v[0][0], by = v[2][1] - v[0][1], bz = v[2][2] - v[0][2];
        double cx = v[3][0] - v[0][0], cy = v[3][1] - v[0][1], cz = v[3][2] - v[0][2];
        return ax * (by * cz - bz * cy) - ay * (bx * cz - bz * cx) + az * (bx * cy - by * cx);
    }

    /** A plane through a leaf, with the data built around it. */
    public record PlaneLeaf(int morton, float[] verts, float[] anchor, float size, Vector3f unitNormal,
                            float offset, int contour, ESVTData contoured, ESVTData plain) {
        /** The plane in world terms: {@code unitNormal . (p - anchor) = offset}. */
        public float distanceToPlane(float[] p) {
            return unitNormal.x * (p[0] - anchor[0]) + unitNormal.y * (p[1] - anchor[1])
                   + unitNormal.z * (p[2] - anchor[2]) - offset;
        }
    }

    /**
     * A slab through the centroid of the leaf at {@code morton}, with the given normal. The plane is written down in
     * world terms from the leaf's own vertices (the decoded unit normal and the world offset
     * {@code n . (centroid - anchor)}), not read back from the encoded position, so a test that checks hits against
     * it does not repeat the reader's arithmetic.
     */
    public static PlaneLeaf planeThroughCentroid(int morton, Vector3f normal) {
        var verts = leafVertices(morton);
        var anchor = anchor(verts);
        float size = size(verts);
        var c = centroid(verts);
        int encoded = ESVTContour.encodeNormal(normal);
        var decoded = ESVTContour.decodeNormal(encoded);
        float magnitude = decoded.length();
        var unit = new Vector3f(decoded);
        unit.scale(1 / magnitude);
        float offset = unit.x * (c[0] - anchor[0]) + unit.y * (c[1] - anchor[1]) + unit.z * (c[2] - anchor[2]);
        float d = offset / size;
        float lo = magnitude * (d - 0.05f), hi = magnitude * (d + 0.05f);
        if (lo < -ESVTContour.BOUND_RANGE || hi > ESVTContour.BOUND_RANGE) {
            throw new IllegalArgumentException("plane outside the encodable range: " + lo + " .. " + hi);
        }
        int contour = ESVTContour.encodeBounds(encoded, lo, hi);
        return new PlaneLeaf(morton, verts, anchor, size, unit, offset, contour, leafWithContour(morton, contour),
                             leafWithContour(morton, 0));
    }

    /** What {@link #assertRaysMeetPlane} saw; {@code removed} counts rays the slab clip dropped from the leaf. */
    public record RayStats(int refined, int removed, int facingUp, int facingDown) {
    }

    /**
     * Cast {@code rays} seeded random rays through random points of the leaf, from outside the unit cube, at
     * {@code contoured} and at {@code plain}, and check each against the plane
     * {@code unitNormal . (p - anchor) = offset}:
     * <ul>
     *   <li>where the plane crosses the ray inside the leaf (with margin), the contoured hit lies on the plane
     *       within {@code tolerance}, its normal faces the ray and is the plane's, and the hit is closer to the
     *       plane than the plain hit, whenever the plain hit is more than twice the tolerance away;</li>
     *   <li>where the crossing is outside the leaf (with margin) and {@code checkOutside}, the reader clips the ray
     *       to the slab: either the ray misses the leaf (counted in {@code removed}) or, when the slab is thick
     *       enough to reach into the leaf along the ray, the hit lies inside the slab.</li>
     * </ul>
     * Rays nearly parallel to the plane are not drawn.
     */
    public static RayStats assertRaysMeetPlane(ESVTData contoured, ESVTData plain, float[] verts, float[] anchor,
                                               Vector3f unitNormal, float offset, float tolerance, boolean checkOutside,
                                               long seed, int rays) {
        var random = new java.util.Random(seed);
        var traversal = new com.hellblazer.luciferase.esvt.traversal.ESVTTraversal();
        int refined = 0, removed = 0, up = 0, down = 0;
        float halfSlab = 0;
        if (contoured.contours().length > 0) {
            int c = contoured.contours()[0];
            halfSlab = ESVTContour.decodePosThick(c)[1] / ESVTContour.decodeNormal(c).length() * size(verts) / 2;
        }
        for (int i = 0; i < rays; i++) {
            // A point inside the leaf and a direction not parallel to the plane
            float a = random.nextFloat(), b = random.nextFloat(), c = random.nextFloat(), d = random.nextFloat();
            float sum = a + b + c + d;
            var p = new float[3];
            for (int k = 0; k < 3; k++) {
                p[k] = (a * verts[k] + b * verts[3 + k] + c * verts[6 + k] + d * verts[9 + k]) / sum;
            }
            var dir = new Vector3f(random.nextFloat() - 0.5f, random.nextFloat() - 0.5f, random.nextFloat() - 0.5f);
            dir.normalize();
            float along = unitNormal.dot(dir);
            if (Math.abs(along) < 0.4f) {
                continue;
            }
            // Start outside the unit cube: p is inside it and the cube's diagonal is under 1.8
            var o = new float[] { p[0] - 2 * dir.x, p[1] - 2 * dir.y, p[2] - 2 * dir.z };
            var plainHit = traversal.castRay(new com.hellblazer.luciferase.esvt.traversal.ESVTRay(o[0], o[1], o[2], dir.x, dir.y, dir.z),
                                             plain.nodes(), null, null, 0);
            var hit = traversal.castRay(new com.hellblazer.luciferase.esvt.traversal.ESVTRay(o[0], o[1], o[2], dir.x, dir.y, dir.z),
                                        contoured.nodes(), contoured.contours(), null, 0);
            org.junit.jupiter.api.Assertions.assertTrue(plainHit.hit, "a ray through a point of the leaf hits it");

            float originSide = unitNormal.x * (o[0] - anchor[0]) + unitNormal.y * (o[1] - anchor[1])
                               + unitNormal.z * (o[2] - anchor[2]) - offset;
            float tPlane = -originSide / along;
            var q = new float[] { o[0] + tPlane * dir.x, o[1] + tPlane * dir.y, o[2] + tPlane * dir.z };
            double bary = minBarycentric(verts, q);
            var hitPoint = new float[] { hit.x, hit.y, hit.z };
            var plainPoint = new float[] { plainHit.x, plainHit.y, plainHit.z };
            float onPlane = Math.abs(unitNormal.x * (hitPoint[0] - anchor[0]) + unitNormal.y * (hitPoint[1] - anchor[1])
                                     + unitNormal.z * (hitPoint[2] - anchor[2]) - offset);
            float plainOff = Math.abs(unitNormal.x * (plainPoint[0] - anchor[0]) + unitNormal.y * (plainPoint[1] - anchor[1])
                                      + unitNormal.z * (plainPoint[2] - anchor[2]) - offset);
            String where = "ray " + i + " origin " + java.util.Arrays.toString(o) + " dir " + dir;
            if (bary > 0.03) {
                org.junit.jupiter.api.Assertions.assertTrue(hit.hit, "a ray whose slab crossing is inside the leaf hits it: "
                                                                     + where);
                org.junit.jupiter.api.Assertions.assertEquals(0f, onPlane, tolerance, "hit must sit on the plane: " + where);
                if (plainOff > 2 * tolerance) {
                    org.junit.jupiter.api.Assertions.assertTrue(onPlane < plainOff,
                                                                "contoured hit must be closer to the plane than the plain hit: " + where);
                }
                org.junit.jupiter.api.Assertions.assertNotNull(hit.normal, "a refined hit carries the plane's normal: " + where);
                org.junit.jupiter.api.Assertions.assertTrue(hit.normal.dot(dir) < 0, "normal faces the ray: " + where);
                org.junit.jupiter.api.Assertions.assertEquals(1f, Math.abs(hit.normal.dot(unitNormal)), 0.01f,
                                                              "normal is the plane's: " + where);
                refined++;
                if (along < 0) {
                    up++;
                } else {
                    down++;
                }
            } else if (bary < -0.03 && checkOutside) {
                if (hit.hit) {
                    org.junit.jupiter.api.Assertions.assertTrue(onPlane <= halfSlab + tolerance,
                                                                "a hit with the plane crossing outside the leaf lies in the slab: "
                                                                + where);
                } else {
                    removed++;
                }
            }
        }
        return new RayStats(refined, removed, up, down);
    }
}
