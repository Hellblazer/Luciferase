package com.hellblazer.luciferase.esvo.app;

import com.hellblazer.luciferase.esvo.core.ESVONodeUnified;
import com.hellblazer.luciferase.esvo.core.ESVOOctreeData;
import com.hellblazer.luciferase.esvo.core.ESVOTreeShape;
import com.hellblazer.luciferase.esvo.io.ESVODeserializer;

import java.io.File;
import java.io.IOException;

/**
 * ESVO Inspect Mode: read an octree file and report what its tree holds.
 *
 * <p>It reads the unified layout that {@code OctreeBuilder} writes ({@link ESVONodeUnified}), the way
 * {@link ESVOTreeShape} walks it: from node 0, the child in slot c of a node at {@code node + offset + popcount(childMask
 * & ((1 << c) - 1))}, the offset through the far-pointer table when the node has the far flag. Every figure is counted
 * from the tree; it estimates nothing (Luciferase-r8jrw, {@code ESVOInspectModeTreeTest}).
 */
public class ESVOInspectMode {

    /** The command: inspect the file and exit with status 1 on a failure or when the tree has structural errors. */
    public static void runInspect(ESVOCommandLine.Config config) {
        int status = inspect(config);
        if (status != 0) {
            System.exit(status);
        }
    }

    /** The command's exit status: 0 for a tree without structural errors, 1 for a failure to read it or for errors in it. */
    static int inspect(ESVOCommandLine.Config config) {
        try {
            return inspectFile(config).errors() > 0 ? 1 : 0;
        } catch (Exception e) {
            System.err.println("\nInspection failed: " + e.getMessage());
            e.printStackTrace();
            return 1;
        }
    }

    /** The command without the exit: prints the report and returns it. */
    static Report inspectFile(ESVOCommandLine.Config config) throws IOException {
        System.out.println("=== ESVO Inspect Mode ===");
        System.out.println("Input file: " + config.inputFile);
        System.out.println();

        validateInputs(config);
        var file = new File(config.inputFile);

        System.out.println("Phase 1: Loading octree file...");
        var data = new ESVODeserializer().deserialize(file.toPath());
        System.out.printf("Loaded octree: %d nodes, %d bytes%n", data.getNodeCount(), file.length());

        System.out.println("\nPhase 2: File information...");
        System.out.println("=== File Information ===");
        System.out.printf("Filename: %s%n", file.getName());
        System.out.printf("Path: %s%n", file.getAbsolutePath());
        System.out.printf("Size: %,d bytes%n", file.length());
        System.out.printf("Last modified: %s%n", new java.util.Date(file.lastModified()));
        System.out.printf("Node count: %,d%n", data.getNodeCount());
        System.out.printf("Far pointer count: %,d%n", data.getFarPointers().length);

        var report = analyze(data);

        System.out.println("\nPhase 3: Structural validation...");
        printValidation(report);

        System.out.println("\nPhase 4: Tree analysis...");
        printTree(report);

        System.out.println("\nPhase 5: Memory...");
        printMemory(data, report);

        System.out.println("\nPhase 6: Format...");
        System.out.printf("Node size: %d bytes (two 32-bit words)%n", ESVONodeUnified.SIZE_BYTES);

        System.out.println("\n=== Inspection Summary ===");
        System.out.println(report.errors() == 0 ? "Octree structure is valid" : "Octree has structural errors");
        System.out.println("\nInspection completed.");
        return report;
    }

    private static void validateInputs(ESVOCommandLine.Config config) {
        var inputFile = new File(config.inputFile);
        if (!inputFile.exists()) {
            throw new IllegalArgumentException("Input file does not exist: " + config.inputFile);
        }
        if (!inputFile.canRead()) {
            throw new IllegalArgumentException("Cannot read input file: " + config.inputFile);
        }
        if (inputFile.length() == 0) {
            throw new IllegalArgumentException("Input file is empty: " + config.inputFile);
        }
    }

    /**
     * What an inspection finds.
     *
     * @param shape          the walk from the root
     * @param validNodes     nodes in the file (reachable or not) whose child slots all name nodes and whose masks agree
     * @param maskMismatches nodes whose leaf mask has a bit that their child mask has not, or a node without children whose
     *                       leaf mask is not 0xFF (the voxel convention)
     * @param maxChildren    the most children any node has
     * @param contoured      nodes with a contour mask
     * @param errors         the problems that make the tree wrong: no root, a child slot that names no node, and a node whose
     *                       masks disagree (the command exits with status 1 when this is not 0)
     */
    record Report(ESVOTreeShape shape, int validNodes, int maskMismatches, int maxChildren, int contoured, int errors) {}

    static Report analyze(ESVOOctreeData data) {
        var shape = ESVOTreeShape.of(data);
        int mismatches = 0, maxChildren = 0, contoured = 0;
        int valid = 0;
        for (int index : data.getNodeIndices()) {
            var node = data.getNode(index);
            boolean agree = true;
            if (node.getChildMask() == 0) {
                agree = node.getLeafMask() == 0xFF;
            } else {
                agree = (node.getLeafMask() & ~node.getChildMask() & 0xFF) == 0;
                maxChildren = Math.max(maxChildren, Integer.bitCount(node.getChildMask()));
            }
            mismatches += agree ? 0 : 1;
            contoured += node.getContourMask() != 0 ? 1 : 0;
            boolean slotsFine = true;
            for (int slot = 0; slot < 8 && slotsFine; slot++) {
                slotsFine = !node.hasChild(slot) || ESVOTreeShape.childIndex(data, node, index, slot) >= 0;
            }
            valid += agree && slotsFine ? 1 : 0;
        }
        int errors = shape.invalidEdges() + (shape.reachable() == 0 ? 1 : 0) + mismatches;
        return new Report(shape, valid, mismatches, maxChildren, contoured, errors);
    }

    private static void printValidation(Report report) {
        var shape = report.shape();
        System.out.println("=== Structural Validation ===");
        if (shape.reachable() == 0) {
            System.err.println("Structural errors found: the data has no root node (node 0)");
        } else if (shape.invalidEdges() > 0) {
            System.err.println("Structural errors found: " + shape.invalidEdges()
                               + " child slots name a node that does not exist or a far-pointer entry the table does not have"
                               + (report.maskMismatches() > 0 ? ", and " + report.maskMismatches() + " nodes have masks that disagree" : ""));
        } else if (report.maskMismatches() > 0) {
            System.err.println("Structural errors found: " + report.maskMismatches()
                               + " nodes have masks that disagree (a leaf bit with no child bit, or no children and a leaf mask other than 0xFF)");
        } else {
            System.out.println("No structural errors found");
        }
        if (shape.revisits() > 0) {
            System.out.printf("Warning: %,d child slots lead to a node another parent already reaches (a shared subtree)%n",
                              shape.revisits());
        }
        if (shape.orphaned() > 0) {
            System.out.printf("Warning: %,d nodes are not reachable from the root%n", shape.orphaned());
        }
        System.out.printf("Valid nodes (masks agree and every child slot names a node, counted over all nodes in the file): %,d of %,d%n",
                          report.validNodes(), shape.nodes());
        System.out.printf("Orphaned nodes: %d%n", shape.orphaned());
        System.out.printf("Invalid pointers: %d%n", shape.invalidEdges());
        System.out.printf("Mask mismatches: %d%n", report.maskMismatches());
    }

    private static void printTree(Report report) {
        var shape = report.shape();
        System.out.println("=== Tree Analysis ===");
        System.out.printf("Tree depth: %d levels%n", shape.depth());
        System.out.printf("Reachable nodes: %,d%n", shape.reachable());
        System.out.printf("Interior nodes: %,d%n", shape.interior());
        System.out.printf("Voxel nodes: %,d%n", shape.terminal());
        System.out.printf("Voxels: %,d%n", shape.voxels());
        if (shape.interior() > 0) {
            System.out.printf("Average children per interior node: %.2f%n", (double) shape.childSlots() / shape.interior());
            System.out.printf("Most children of any node: %d%n", report.maxChildren());
            System.out.printf("Child slots used: %,d of %,d%n", shape.childSlots(), 8L * shape.interior());
        }
        System.out.printf("Nodes with the far flag: %,d%n", shape.farNodes());
    }

    private static void printMemory(ESVOOctreeData data, Report report) {
        var shape = report.shape();
        long nodeBytes = (long) data.getNodeCount() * ESVONodeUnified.SIZE_BYTES;
        long farBytes = 4L * data.getFarPointers().length;
        System.out.println("=== Memory ===");
        System.out.printf("Nodes: %,d bytes%n", nodeBytes);
        System.out.printf("Far pointers: %,d (%,d bytes)%n", data.getFarPointers().length, farBytes);
        System.out.printf("Total: %,d bytes%n", nodeBytes + farBytes);
        if (shape.voxels() > 0) {
            System.out.printf("Bytes per voxel: %.2f%n", (nodeBytes + farBytes) / (double) shape.voxels());
        }
        if (report.contoured() > 0) {
            System.out.printf("Contoured nodes: %,d%n", report.contoured());
        }
    }
}
