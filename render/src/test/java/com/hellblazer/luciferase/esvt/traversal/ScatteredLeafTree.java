// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.traversal;

import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.core.ESVTNodeUnified;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.TreeMap;

/**
 * A cube-root tree of a few leaves at one depth, each at the end of its own random path: a way to put leaves at depth 21
 * without a model of billions of them. A leaf of depth {@code d} spans a cube of edge {@code 2^-d}.
 *
 * @param data   the tree, without contours
 * @param leaves each leaf's four vertices, twelve floats
 */
public record ScatteredLeafTree(ESVTData data, List<float[]> leaves, int depth) {

    private static final class Node {
        final int                   type;
        final TreeMap<Integer, Node> children = new TreeMap<>();

        Node(int type) {
            this.type = type;
        }
    }

    public static ScatteredLeafTree of(int depth, int count, long seed) {
        var random = new Random(seed);
        var root = new Node(ESVTChildGeometry.CUBE_ROOT);
        var leaves = new ArrayList<float[]>();
        for (int i = 0; i < count; i++) {
            var node = root;
            var vertices = new float[12];
            boolean fresh = false;
            // the cube root's slot (six of them), then one Bey child per level of depth
            for (int step = 0; step <= depth; step++) {
                int slot = random.nextInt(step == 0 ? 6 : 8);
                var child = new float[12];
                ESVTChildGeometry.childVertices(vertices, slot, node.type, child);
                vertices = child;
                var next = node.children.get(slot);
                if (next == null) {
                    next = new Node(ESVTChildGeometry.childType(node.type, slot));
                    node.children.put(slot, next);
                    fresh = true;
                }
                node = next;
            }
            if (fresh) {
                leaves.add(vertices);
            }
        }
        return new ScatteredLeafTree(assemble(root, depth, leaves.size()), leaves, depth);
    }

    /** Breadth first, so that the children of a node are next to each other; every leaf is {@code depth + 1} steps down. */
    private static ESVTData assemble(Node root, int depth, int leafCount) {
        record Placed(Node node, int level) {
        }
        var queue = new ArrayDeque<Placed>();
        var nodes = new ArrayList<ESVTNodeUnified>();
        queue.add(new Placed(root, 0));
        int next = 1;
        while (!queue.isEmpty()) {
            var placed = queue.poll();
            var unified = new ESVTNodeUnified((byte) placed.node().type);
            int index = nodes.size();
            int mask = 0;
            for (var entry : placed.node().children.entrySet()) {
                mask |= 1 << entry.getKey();
                queue.add(new Placed(entry.getValue(), placed.level() + 1));
            }
            if (mask != 0) {
                unified.setChildMask(mask);
                unified.setLeafMask(placed.level() == depth ? mask : 0);
                unified.setChildPtr(next - index);
                next += placed.node().children.size();
            }
            nodes.add(unified);
        }
        return new ESVTData(nodes.toArray(new ESVTNodeUnified[0]), ESVTChildGeometry.CUBE_ROOT, depth, leafCount,
                            nodes.size() - leafCount);
    }

    /**
     * One ray at the centroid of each leaf, six floats each (origin, unit direction): seven in eight from 2 away from the
     * cube's centre, one in eight from a point inside the cube.
     */
    public float[] centroidRays(long seed) {
        var random = new Random(seed);
        var rays = new float[leaves.size() * 6];
        for (int i = 0; i < leaves.size(); i++) {
            var target = centroid(i);
            var origin = new double[3];
            if (i % 8 == 7) {
                for (int axis = 0; axis < 3; axis++) {
                    origin[axis] = random.nextFloat();
                }
            } else {
                double x = random.nextGaussian(), y = random.nextGaussian(), z = random.nextGaussian();
                double length = Math.sqrt(x * x + y * y + z * z);
                origin[0] = (float) (0.5 + 2 * x / length);
                origin[1] = (float) (0.5 + 2 * y / length);
                origin[2] = (float) (0.5 + 2 * z / length);
            }
            double dx = target[0] - (float) origin[0], dy = target[1] - (float) origin[1],
                   dz = target[2] - (float) origin[2];
            double length = Math.sqrt(dx * dx + dy * dy + dz * dz);
            rays[6 * i] = (float) origin[0];
            rays[6 * i + 1] = (float) origin[1];
            rays[6 * i + 2] = (float) origin[2];
            rays[6 * i + 3] = (float) (dx / length);
            rays[6 * i + 4] = (float) (dy / length);
            rays[6 * i + 5] = (float) (dz / length);
        }
        return rays;
    }

    public double[] centroid(int leaf) {
        var v = leaves.get(leaf);
        var c = new double[3];
        for (int axis = 0; axis < 3; axis++) {
            c[axis] = ((double) v[axis] + v[3 + axis] + v[6 + axis] + v[9 + axis]) / 4;
        }
        return c;
    }
}
