package com.hellblazer.luciferase.esvo.dag;

import com.hellblazer.luciferase.esvo.core.ESVOOctreeData;
import com.hellblazer.luciferase.esvo.core.ESVORay;
import com.hellblazer.luciferase.esvo.core.ESVOTraversal;
import com.hellblazer.luciferase.esvo.core.OctreeBuilder;
import com.hellblazer.luciferase.esvt.builder.ContourFixtures;
import com.hellblazer.luciferase.geometry.Point3i;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A DAG built from the output of {@link OctreeBuilder} holds the same voxels and answers the same rays as the tree it
 * was built from (Luciferase-r8jrw). The DAG has no reader of its own in the tree (the OpenCL kernel is the only
 * traversal of it), so the voxels are decoded by walking the child-pointer array, and the rays are cast by a plain
 * front-to-back descent over the cells that is written here and shares no code with {@link ESVOTraversal}.
 */
class DAGBuilderTreeTest {

    static ESVOOctreeData tree(List<Point3i> voxels, int depth) {
        try (var builder = new OctreeBuilder(depth)) {
            return builder.buildFromVoxels(voxels, depth);
        }
    }

    /** The voxels of the DAG: the (x, y, z) of every childless node below the root, found through the child-pointer array. */
    static Set<Point3i> decode(DAGOctreeData dag, int depth) {
        var voxels = new HashSet<Point3i>();
        walk(dag, 0, 0, 0, 0, 0, depth, voxels);
        return voxels;
    }

    private static void walk(DAGOctreeData dag, int index, int level, int x, int y, int z, int depth, Set<Point3i> out) {
        var node = dag.nodes()[index];
        if (node.getChildMask() == 0) {
            if (level > 0) {
                assertEquals(depth, level, "a voxel is a node of the deepest level");
                assertEquals(0xFF, node.getLeafMask(), "a voxel has the leaf mask 0xFF");
                out.add(new Point3i(x, y, z));
            }
            return;
        }
        for (int slot = 0; slot < 8; slot++) {
            if (node.hasChild(slot)) {
                int child = dag.resolveChildIndex(index, node, slot);
                walk(dag, child, level + 1, x * 2 + (slot & 1), y * 2 + ((slot >> 1) & 1), z * 2 + ((slot >> 2) & 1), depth, out);
            }
        }
    }

    /**
     * The entry distance of the ray {@code o + t d}, t in [0, 1], into the nearest voxel of the DAG, or -1 for a miss: the
     * children of a node are tried in the order of the distance at which the ray enters their cells, and the first voxel
     * found is the nearest.
     */
    private static double cast(DAGOctreeData dag, double[] o, double[] d) {
        return cast(dag, 0, 0, o, d, 0, 0, 0, 1.0);
    }

    private static double cast(DAGOctreeData dag, int index, int level, double[] o, double[] d, double x, double y, double z, double size) {
        double[] range = enter(o, d, x, y, z, size);
        if (range == null) {
            return -1;
        }
        var node = dag.nodes()[index];
        if (node.getChildMask() == 0) {
            return level > 0 ? range[0] : -1;
        }
        double half = size / 2;
        var order = new ArrayList<double[]>();   // {entry, slot}
        for (int slot = 0; slot < 8; slot++) {
            if (node.hasChild(slot)) {
                double[] r = enter(o, d, x + (slot & 1) * half, y + ((slot >> 1) & 1) * half, z + ((slot >> 2) & 1) * half, half);
                if (r != null) {
                    order.add(new double[] { r[0], slot });
                }
            }
        }
        order.sort((a, b) -> Double.compare(a[0], b[0]));
        for (var entry : order) {
            int slot = (int) entry[1];
            double t = cast(dag, dag.resolveChildIndex(index, node, slot), level + 1, o, d, x + (slot & 1) * half,
                            y + ((slot >> 1) & 1) * half, z + ((slot >> 2) & 1) * half, half);
            if (t >= 0) {
                return t;
            }
        }
        return -1;
    }

    /** {entry, exit} of the ray over t in [0, 1] into the cube at (x, y, z) of the given size, or null. */
    private static double[] enter(double[] o, double[] d, double x, double y, double z, double size) {
        double lo = 0, hi = 1;
        double[] min = { x, y, z };
        for (int a = 0; a < 3; a++) {
            if (Math.abs(d[a]) < 1e-12) {
                if (o[a] < min[a] || o[a] >= min[a] + size) {
                    return null;
                }
                continue;
            }
            double t1 = (min[a] - o[a]) / d[a], t2 = (min[a] + size - o[a]) / d[a];
            lo = Math.max(lo, Math.min(t1, t2));
            hi = Math.min(hi, Math.max(t1, t2));
        }
        // lo starts at 0, so a ray that starts inside the cell enters it at t = 0
        return lo <= hi ? new double[] { lo, hi } : null;
    }

    private static void sameRays(ESVOOctreeData source, DAGOctreeData dag, int count, long seed, int minMisses) {
        sameRays(source, dag, count, seed, minMisses, null, 0);
    }

    /** As above; with {@code aim} every second ray is aimed at the centre of one of those voxels (of a tree of the given depth), for a tree too sparse for random rays to meet. */
    static void sameRays(ESVOOctreeData source, DAGOctreeData dag, int count, long seed, int minMisses, List<Point3i> aim, int depth) {
        var tree = ESVOTraversal.Tree.of(source);
        var random = new Random(seed);
        int hits = 0, misses = 0;
        for (int i = 0; i < count; i++) {
            double[] o = new double[3];
            if (i % 5 == 4) {
                for (int a = 0; a < 3; a++) {
                    o[a] = 0.05 + 0.9 * random.nextDouble();
                }
            } else {
                double theta = random.nextDouble() * 2 * Math.PI, phi = Math.acos(2 * random.nextDouble() - 1);
                o[0] = 0.5 + 2.0 * Math.sin(phi) * Math.cos(theta);
                o[1] = 0.5 + 2.0 * Math.sin(phi) * Math.sin(theta);
                o[2] = 0.5 + 2.0 * Math.cos(phi);
            }
            double[] target = { 0.05 + 0.9 * random.nextDouble(), 0.05 + 0.9 * random.nextDouble(), 0.05 + 0.9 * random.nextDouble() };
            if (aim != null && i % 2 == 0) {
                var voxel = aim.get(random.nextInt(aim.size()));
                double cell = 1.0 / (1 << depth);
                target = new double[] { (voxel.x + 0.5) * cell, (voxel.y + 0.5) * cell, (voxel.z + 0.5) * cell };
            }
            double[] d = { target[0] - o[0], target[1] - o[1], target[2] - o[2] };
            double length = Math.sqrt(d[0] * d[0] + d[1] * d[1] + d[2] * d[2]);
            double span = 6.0 / length;
            for (int a = 0; a < 3; a++) {
                d[a] *= span;
            }
            var reader = ESVOTraversal.castRay(new ESVORay((float) o[0], (float) o[1], (float) o[2], (float) d[0], (float) d[1], (float) d[2]), tree);
            double t = cast(dag, o, d);
            var where = "ray " + i + " from " + java.util.Arrays.toString(o) + " towards " + java.util.Arrays.toString(target);
            assertEquals(reader.hit, t >= 0, "hit: " + where);
            if (reader.hit) {
                hits++;
                assertEquals(reader.t, t, 1e-4, "entry distance: " + where);
            } else {
                misses++;
            }
        }
        assertTrue(hits >= count / 5 && misses >= minMisses, "the rays mix hits (" + hits + ") and misses (" + misses + ")");
    }

    private static void check(List<Point3i> voxels, int depth, boolean expectFar, int minMisses) {
        var source = tree(voxels, depth);
        assertEquals(expectFar, source.getFarPointers().length > 0, "far pointers in the source tree");
        var dag = DAGBuilder.from(source).build();
        assertTrue(dag.nodes().length < source.getNodeCount(), "the DAG shares nodes: " + dag.nodes().length + " of " + source.getNodeCount());
        assertEquals(new HashSet<>(voxels), decode(dag, depth), "the DAG decodes to the voxels the tree was built from");
        sameRays(source, dag, 4000, 11L, minMisses);
    }

    @Test
    void aBlockKeepsItsVoxelsAndAnswersTheSameRays() {
        check(ContourFixtures.block(8, 24, 8, 24, 8, 24), 5, false, 200);
    }

    @Test
    void aBlockWhoseSourceTreeHasFarPointersToo() {
        check(ContourFixtures.block(4, 60, 4, 60, 4, 60), 6, true, 5);
    }

    @Test
    void aSphereKeepsItsVoxelsAndAnswersTheSameRays() {
        // 13552 nodes in the source tree and about 400 unique ones: the voxels all share one node
        check(ContourFixtures.sphere(16, 16, 16, 14), 5, false, 200);
    }

    /** The voxels of a tree that shares little: {@code count} distinct ones scattered over a cube of side 2^depth. */
    /** A pattern of 3 voxels repeated in every 8-cube of a cube of 2^depth, so that the DAG shares most of the tree. */
    static List<Point3i> repeated(int depth) {
        var voxels = new ArrayList<Point3i>();
        int cells = (1 << depth) / 8;
        for (int cx = 0; cx < cells; cx++) {
            for (int cy = 0; cy < cells; cy++) {
                for (int cz = 0; cz < cells; cz++) {
                    voxels.add(new Point3i(cx * 8 + 1, cy * 8 + 2, cz * 8 + 3));
                    voxels.add(new Point3i(cx * 8 + 6, cy * 8 + 6, cz * 8 + 1));
                    voxels.add(new Point3i(cx * 8 + 2, cy * 8 + 5, cz * 8 + 7));
                }
            }
        }
        return voxels;
    }

    /**
     * A tree with real sharing: the 8-cube pattern repeated through a cube of 128 gives a DAG a fraction of the source's size,
     * the voxels decoded through it are the input voxels, and 4,000 rays agree with the source tree.
     */
    @Test
    void aTreeWithRealSharingDecodesToItsVoxelsAndIsReadAsTheSourceIs() {
        var voxels = repeated(7);
        var source = tree(voxels, 7);
        var dag = DAGBuilder.from(source).build();
        assertTrue(dag.nodeCount() * 10 < source.nodeCount(), "the sharing is real: " + dag.nodeCount() + " DAG nodes of " + source.nodeCount());
        assertEquals(new HashSet<>(voxels), decode(dag, 7));
        sameRays(source, dag, 4000, 11L, 1, voxels, 7);
    }

    private static List<Point3i> scattered(int count, int depth, long seed) {
        int size = 1 << depth;
        var random = new Random(seed);
        var voxels = new LinkedHashSet<Point3i>();
        while (voxels.size() < count) {
            voxels.add(new Point3i(random.nextInt(size), random.nextInt(size), random.nextInt(size)));
        }
        return new ArrayList<>(voxels);
    }

    /**
     * The 14-bit child pointer of a node is an offset from the base of its page of 2048 nodes (Luciferase-r8jrw). The page
     * bases are the running total of the children of the nodes before the page, no node has the far flag, and the offset of
     * a node is the children of the nodes before it in its page: at most 8 * 2047 = 16376.
     */
    @Test
    void thePageBasesAreTheRunningTotalOfTheChildrenAndNoNodeHasTheFarFlag() {
        var voxels = scattered(8000, 10, 3);
        var source = tree(voxels, 10);
        var dag = DAGBuilder.from(source).build();
        assertTrue(dag.getChildPointers().length > (1 << 14), "more entries than a 14-bit pointer addresses: " + dag.getChildPointers().length);
        assertEquals(DAGOctreeData.pageCount(dag.nodeCount()), dag.getPageBases().length, "a base for each page of 2048 nodes");
        assertTrue(dag.getPageBases().length > 5, "pages: " + dag.getPageBases().length);
        assertEquals(0, dag.getFarPointers().length, "a DAG has no far table");
        int total = 0, maxOffset = 0;
        for (int i = 0; i < dag.nodeCount(); i++) {
            var node = dag.nodes()[i];
            assertTrue(!node.isFar(), "node " + i + " has no far flag");
            if ((i & (DAGOctreeData.NODES_PER_PAGE - 1)) == 0) {
                assertEquals(total, dag.getPageBases()[i >> DAGOctreeData.PAGE_SHIFT], "the base of the page of node " + i);
            }
            if (node.getChildMask() != 0) {
                assertEquals(total, dag.getPageBases()[i >> DAGOctreeData.PAGE_SHIFT] + node.getChildPtr(), "the entry where node " + i + " begins");
                maxOffset = Math.max(maxOffset, node.getChildPtr());
                total += Integer.bitCount(node.getChildMask());
            }
        }
        assertEquals(dag.getChildPointers().length, total, "the runs fill the child-pointer table");
        assertTrue(maxOffset > 1000 && maxOffset <= DAGOctreeData.MAX_PAGE_OFFSET, "the largest offset in a page: " + maxOffset);
        assertEquals(new HashSet<>(voxels), decode(dag, 10), "the DAG decodes to the voxels the tree was built from");
        sameRays(source, dag, 4000, 11L, 100, voxels, 10);
    }

    /** The node count that fills the pages exactly and one more: a node on the first slot of a page has offset 0. */
    @Test
    void aPageHoldsTheOffsetsOfItsNodesWhateverTheirChildren() {
        // a node with all 8 children, 2048 of them in a page, is the largest page: 8 * 2047 entries before the last node
        assertEquals(8 * (DAGOctreeData.NODES_PER_PAGE - 1), DAGOctreeData.MAX_PAGE_OFFSET - 7, "the offset of the last node of a page of full nodes");
        assertTrue(8 * (DAGOctreeData.NODES_PER_PAGE - 1) <= DAGOctreeData.MAX_PAGE_OFFSET);
        assertEquals(0, DAGOctreeData.pageCount(0));
        assertEquals(1, DAGOctreeData.pageCount(1));
        assertEquals(1, DAGOctreeData.pageCount(DAGOctreeData.NODES_PER_PAGE));
        assertEquals(2, DAGOctreeData.pageCount(DAGOctreeData.NODES_PER_PAGE + 1));
        assertEquals(1 << 20, DAGOctreeData.pageCount(Integer.MAX_VALUE), "the pages of the most nodes an int indexes");
    }
}
