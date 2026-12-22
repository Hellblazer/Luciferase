package com.hellblazer.luciferase.esvo.app;

import com.hellblazer.luciferase.esvo.core.ESVONodeUnified;
import com.hellblazer.luciferase.esvo.core.ESVOOctreeData;
import com.hellblazer.luciferase.esvo.core.ESVOTreeShape;
import com.hellblazer.luciferase.esvo.core.OctreeBuilder;
import com.hellblazer.luciferase.esvo.io.ESVODeserializer;
import com.hellblazer.luciferase.esvo.io.ESVOSerializer;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeSet;

/**
 * ESVO Optimize Mode: lay an octree file out again.
 *
 * <p>It works on the unified layout ({@link ESVONodeUnified}) that {@code OctreeBuilder} writes: the children of a node
 * are in consecutive indices in slot order, a node reaches them by a pointer relative to itself, and by an entry of
 * the far-pointer table when the offset does not fit in 14 bits. Every pass keeps the leaf mask, the child mask, the
 * contour fields and the voxels of each node, rebuilds the far-pointer table, and keeps the tree: the output casts the
 * same rays as the input (Luciferase-r8jrw, {@code ESVOOptimizeModeTest}).
 *
 * <p>The passes:
 * <ol>
 *   <li>Remove orphaned nodes: nodes no walk from the root reaches are dropped and the rest keep their order.</li>
 *   <li>Consolidate sparse regions: not done. A node with one child cannot be merged into its parent without
 *       changing the size and position of what lies below it.</li>
 *   <li>Lay the nodes out depth first: the children of a node take the next free consecutive indices and the groups
 *       are placed one after the other, so a node's children are near it and the far-pointer table stays short. It is
 *       the layout {@code OctreeBuilder} writes. A breadth-first layout puts a node a whole level's width from its
 *       children and overflows the far-pointer table on a large tree.</li>
 *   <li>Remove redundant nodes: not done; the format has no shared subtree a pass could point two parents at without
 *       breaking the consecutive children.</li>
 * </ol>
 * A pass that cannot be made correct on the tree it is given returns the tree as it is and prints why. The output
 * states counts and sizes of the tree before and after, and nothing it did not measure.
 */
public class ESVOOptimizeMode {

    /** The largest far-pointer table the builder allows, 16383 entries: one fewer than the 14-bit far index could address. */
    static final int MAX_FAR_POINTERS = OctreeBuilder.MAX_FAR_POINTERS;
    /** The largest offset a node holds in its own child pointer. */
    private static final int MAX_NEAR_OFFSET = (1 << 14) - 1;

    /** The command: optimize the file and exit with status 1 on a failure. */
    public static void runOptimize(ESVOCommandLine.Config config) {
        try {
            optimizeFile(config);
        } catch (Exception e) {
            System.err.println("\nOptimization failed: " + e.getMessage());
            e.printStackTrace();
            System.exit(1);
        }
    }

    /** The command without the exit: read the input file, run the passes, write the output file. */
    static void optimizeFile(ESVOCommandLine.Config config) throws Exception {
        System.out.println("=== ESVO Optimize Mode ===");
        System.out.println("Input file: " + config.inputFile);
        System.out.println("Output file: " + config.outputFile);
        System.out.println();

        validateInputs(config);

        System.out.println("Phase 1: Loading octree...");
        var original = new ESVODeserializer().deserialize(new File(config.inputFile).toPath());
        System.out.printf("Loaded %,d nodes and %,d far pointers%n", original.getNodeCount(), original.getFarPointers().length);

        System.out.println("\nPhase 2: Analyzing original structure...");
        printStructure("Original", original);

        System.out.println("\nPhase 3: Applying optimization passes...");
        var optimized = optimize(original);

        System.out.println("\nPhase 4: Analyzing optimized structure...");
        printStructure("Optimized", optimized);

        System.out.println("\nPhase 5: Saving optimized octree...");
        new ESVOSerializer().serialize(optimized, new File(config.outputFile).toPath());
        System.out.printf("Wrote %,d bytes%n", new File(config.outputFile).length());

        System.out.println("\nPhase 6: Summary...");
        printSummary(original, optimized);
        System.out.println("\nOptimization completed.");
    }

    private static void validateInputs(ESVOCommandLine.Config config) {
        var inputFile = new File(config.inputFile);
        if (!inputFile.exists()) {
            throw new IllegalArgumentException("Input file does not exist: " + config.inputFile);
        }
        if (!inputFile.canRead()) {
            throw new IllegalArgumentException("Cannot read input file: " + config.inputFile);
        }
        var outputDir = new File(config.outputFile).getParentFile();
        if (outputDir != null && !outputDir.exists() && !outputDir.mkdirs()) {
            throw new IllegalArgumentException("Cannot create output directory: " + outputDir);
        }
    }

    // ------------------------------------------------------------------------------------------------------------
    // The passes
    // ------------------------------------------------------------------------------------------------------------

    /** Run the passes over {@code data}; the result is {@code data} itself when no pass changed it. */
    public static ESVOOctreeData optimize(ESVOOctreeData data) {
        System.out.println("Starting optimization pipeline...");
        var nodes = data;
        System.out.println("  Pass 1: Removing orphaned nodes...");
        nodes = removeOrphanedNodes(nodes);
        System.out.println("  Pass 2: Consolidating sparse regions...");
        System.out.println("    not changed: a node with one child cannot be merged into its parent without changing the size and"
                           + " position of what lies below it; no consolidation is done");
        System.out.println("  Pass 3: Laying the nodes out depth first...");
        nodes = layOutDepthFirst(nodes);
        System.out.println("  Pass 4: Removing redundant nodes...");
        System.out.println("    not changed: the format has no shared subtree a pass could point two parents at without breaking"
                           + " the consecutive children; no redundant node is removed");
        System.out.printf("Pipeline: %,d -> %,d nodes%n", data.getNodeCount(), nodes.getNodeCount());
        return nodes;
    }

    /** The reason {@code data} cannot be rewritten, or null. */
    private static String unreadable(ESVOTreeShape shape, ESVOOctreeData data) {
        if (shape.reachable() == 0) {
            return "the data has no root (no node 0)";
        }
        if (shape.invalidEdges() > 0) {
            return shape.invalidEdges() + " child slots name a child that is not a node or a far-pointer entry the table does not have";
        }
        return null;
    }

    static ESVOOctreeData removeOrphanedNodes(ESVOOctreeData data) {
        var shape = ESVOTreeShape.of(data);
        var problem = unreadable(shape, data);
        if (problem != null) {
            System.out.println("    not changed: " + problem);
            return data;
        }
        if (shape.orphaned() == 0) {
            System.out.println("    not changed: no orphaned node");
            return data;
        }
        var reachable = new TreeSet<Integer>();
        collect(data, 0, reachable);
        var newIndex = new HashMap<Integer, Integer>();
        int next = 0;
        for (int old : reachable) {
            newIndex.put(old, next++);
        }
        var result = rewrite(data, newIndex, MAX_FAR_POINTERS);
        if (result.reason() != null) {
            System.out.println("    not changed: " + result.reason());
            return data;
        }
        System.out.printf("    Removed %,d orphaned nodes%n", shape.orphaned());
        return result.data();
    }

    static ESVOOctreeData layOutDepthFirst(ESVOOctreeData data) {
        return layOutDepthFirst(data, MAX_FAR_POINTERS);
    }

    /** As {@link #layOutDepthFirst(ESVOOctreeData)}, with the far-pointer table capped at {@code maxFar} entries (a test hook). */
    static ESVOOctreeData layOutDepthFirst(ESVOOctreeData data, int maxFar) {
        var shape = ESVOTreeShape.of(data);
        var problem = unreadable(shape, data);
        if (problem == null && shape.revisits() > 0) {
            problem = shape.revisits() + " child slots lead to a node another parent already reaches; laying the tree out again would copy it";
        }
        if (problem == null && shape.orphaned() > 0) {
            problem = shape.orphaned() + " orphaned nodes remain; the layout covers the nodes a walk from the root reaches";
        }
        if (problem == null && shape.depth() > ESVOTreeShape.MAX_DEPTH) {
            problem = "the tree is " + shape.depth() + " levels deep, and the format holds at most " + ESVOTreeShape.MAX_DEPTH
                      + " (the reader's stack and the kernels' stack); a chain that long is not a tree this format can describe";
        }
        if (problem != null) {
            System.out.println("    not changed: " + problem);
            return data;
        }
        var newIndex = new HashMap<Integer, Integer>();
        newIndex.put(0, 0);
        place(data, newIndex);
        var result = rewrite(data, newIndex, maxFar);
        if (result.reason() != null) {
            System.out.println("    not changed: " + result.reason());
            return data;
        }
        if (sameLayout(data, result.data())) {
            System.out.println("    not changed: the nodes are already in depth-first order");
            return data;
        }
        System.out.printf("    Laid out %,d nodes depth first; far pointers %,d -> %,d%n", result.data().getNodeCount(),
                          data.getFarPointers().length, result.data().getFarPointers().length);
        return result.data();
    }

    private static void collect(ESVOOctreeData data, int index, java.util.Set<Integer> found) {
        var stack = new java.util.ArrayDeque<Integer>();
        stack.push(index);
        found.add(index);
        while (!stack.isEmpty()) {
            int at = stack.pop();
            var node = data.getNode(at);
            for (int slot = 0; slot < 8; slot++) {
                int child = ESVOTreeShape.childIndex(data, node, at, slot);
                if (child >= 0 && found.add(child)) {
                    stack.push(child);
                }
            }
        }
    }

    /**
     * The children of a node take the next consecutive indices, then each child's children in turn, depth first. Done
     * with a stack of its own: a chain of nodes that is 50,000 deep must not take the call stack with it.
     */
    private static void place(ESVOOctreeData data, Map<Integer, Integer> newIndex) {
        var pending = new java.util.ArrayDeque<Integer>();
        pending.push(0);
        int next = 1;
        var group = new int[8];
        while (!pending.isEmpty()) {
            int parent = pending.pop();
            var node = data.getNode(parent);
            if (node.getChildMask() == 0) {
                continue;
            }
            int count = 0;
            for (int slot = 0; slot < 8; slot++) {
                int child = ESVOTreeShape.childIndex(data, node, parent, slot);
                if (child >= 0) {
                    group[count++] = child;
                    newIndex.put(child, next++);
                }
            }
            // the first child is the next one placed: push the last one first
            for (int i = count - 1; i >= 0; i--) {
                pending.push(group[i]);
            }
        }
    }

    private record Rewritten(ESVOOctreeData data, String reason) {}

    /**
     * The nodes of {@code data} that {@code newIndex} names, each at its new index, with child pointers (and a rebuilt
     * far-pointer table) that lead to the children where they are now.
     */
    private static Rewritten rewrite(ESVOOctreeData data, Map<Integer, Integer> newIndex, int maxFar) {
        var out = new ESVOOctreeData(data.getMaxSizeBytes());
        var far = new ArrayList<Integer>();
        for (var entry : newIndex.entrySet()) {
            int old = entry.getKey(), at = entry.getValue();
            var node = data.getNode(old);
            if (node.getChildMask() == 0) {
                out.setNode(at, node);
                continue;
            }
            int first = -1, previous = -1;
            for (int slot = 0; slot < 8; slot++) {
                int child = ESVOTreeShape.childIndex(data, node, old, slot);
                if (child < 0) {
                    continue;
                }
                int moved = newIndex.get(child);
                if (first < 0) {
                    first = moved;
                } else if (moved != previous + 1) {
                    return new Rewritten(null, "the children of node " + old + " are not in consecutive indices after the change");
                }
                previous = moved;
            }
            int offset = first - at;
            boolean isFar = offset > MAX_NEAR_OFFSET || offset < 0;
            int pointer = offset;
            if (isFar) {
                if (far.size() >= maxFar) {
                    return new Rewritten(null, "the layout needs more than " + maxFar + " far pointers, the most the builder allows"
                                               + " (" + MAX_FAR_POINTERS + "; the 14-bit far index could address one more)");
                }
                pointer = far.size();
                far.add(offset);
            }
            out.setNode(at, new ESVONodeUnified((byte) node.getLeafMask(), (byte) node.getChildMask(), isFar, pointer,
                                                (byte) node.getContourMask(), node.getContourPtr()));
        }
        out.setFarPointers(far.stream().mapToInt(Integer::intValue).toArray());
        out.updateStatistics();
        return new Rewritten(out, null);
    }

    /** Whether each node of {@code a} has the masks and the first child of the node of {@code b} at its index. */
    private static boolean sameLayout(ESVOOctreeData a, ESVOOctreeData b) {
        if (a.getNodeCount() != b.getNodeCount()) {
            return false;
        }
        for (int index : a.getNodeIndices()) {
            var x = a.getNode(index);
            var y = b.getNode(index);
            if (y == null || x.getChildMask() != y.getChildMask() || x.getLeafMask() != y.getLeafMask()
                || x.getContourDescriptor() != y.getContourDescriptor()) {
                return false;
            }
            if (x.getChildMask() != 0) {
                int slot = Integer.numberOfTrailingZeros(x.getChildMask());
                if (ESVOTreeShape.childIndex(a, x, index, slot) != ESVOTreeShape.childIndex(b, y, index, slot)) {
                    return false;
                }
            }
        }
        return true;
    }

    // ------------------------------------------------------------------------------------------------------------
    // Output
    // ------------------------------------------------------------------------------------------------------------

    private static long bytes(ESVOOctreeData data) {
        return (long) data.getNodeCount() * ESVONodeUnified.SIZE_BYTES + 4L * data.getFarPointers().length;
    }

    private static void printStructure(String label, ESVOOctreeData data) {
        var shape = ESVOTreeShape.of(data);
        System.out.printf("=== %s Structure ===%n", label);
        System.out.printf("Total nodes: %,d%n", shape.nodes());
        System.out.printf("Reachable nodes: %,d%n", shape.reachable());
        System.out.printf("Orphaned nodes: %,d%n", shape.orphaned());
        System.out.printf("Interior nodes: %,d%n", shape.interior());
        System.out.printf("Voxels: %,d%n", shape.voxels());
        System.out.printf("Depth: %d%n", shape.depth());
        System.out.printf("Far pointers: %,d (nodes with the far flag: %,d)%n", data.getFarPointers().length, shape.farNodes());
        System.out.printf("Invalid child slots: %,d%n", shape.invalidEdges());
        System.out.printf("Size: %,d bytes%n", bytes(data));
    }

    private static void printSummary(ESVOOctreeData original, ESVOOctreeData optimized) {
        System.out.println("=== Result ===");
        System.out.printf("Nodes: %,d -> %,d%n", original.getNodeCount(), optimized.getNodeCount());
        System.out.printf("Far pointers: %,d -> %,d%n", original.getFarPointers().length, optimized.getFarPointers().length);
        System.out.printf("Size: %,d -> %,d bytes%n", bytes(original), bytes(optimized));
        System.out.printf("Voxels: %,d -> %,d%n", ESVOTreeShape.of(original).voxels(), ESVOTreeShape.of(optimized).voxels());
    }
}
