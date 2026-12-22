/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.esvo.app;

import com.hellblazer.luciferase.esvo.core.ESVONodeUnified;
import com.hellblazer.luciferase.esvo.core.ESVOOctreeData;
import com.hellblazer.luciferase.esvo.core.ESVOTreeShape;
import com.hellblazer.luciferase.esvo.core.TreeRays;
import com.hellblazer.luciferase.esvo.io.ESVODeserializer;
import com.hellblazer.luciferase.esvo.io.ESVOSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ESVOOptimizeMode} on trees {@code OctreeBuilder} wrote, through a file as the command does (Luciferase-r8jrw).
 *
 * <p>It converted the nodes to {@code ESVONode}, which has no leaf mask and no far flag, read the child pointer as an
 * absolute index of the first child and took the children at {@code pointer + octant}, so its output was another tree
 * (and it wrote leaf mask 0 and far false). It works on the unified layout now, and the tests cast the same rays
 * through the input and through the output of the command, ray for ray.
 */
class ESVOOptimizeModeTest {

    private static final int RAYS = 3000;

    private static ESVOCommandLine.Config config(Path in, Path out) {
        var config = new ESVOCommandLine.Config();
        config.inputFile = in.toString();
        config.outputFile = out.toString();
        config.numLevels = 5;
        return config;
    }

    private String lastOutput = "";

    private String run(ESVOCommandLine.Config config) throws Exception {
        var captured = new ByteArrayOutputStream();
        var original = System.out;
        System.setOut(new PrintStream(captured, true));
        try {
            ESVOOptimizeMode.optimizeFile(config);
        } finally {
            System.setOut(original);
        }
        lastOutput = captured.toString();
        return lastOutput;
    }

    private ESVOOctreeData roundTrip(ESVOOctreeData input, Path dir) throws Exception {
        var in = dir.resolve("in.esvo");
        var out = dir.resolve("out.esvo");
        new ESVOSerializer().serialize(input, in);
        run(config(in, out));
        return new ESVODeserializer().deserialize(out);
    }

    @Test
    void anOptimizedBuilderTreeCastsTheSameRays(@TempDir Path dir) throws Exception {
        var input = TreeRays.block(8, 24, 5);
        var output = roundTrip(input, dir);

        assertTrue(TreeRays.assertSameRays(input, output, RAYS, 1L) > 300, "the comparison covers hits");
        assertEquals(TreeRays.voxels(input), TreeRays.voxels(output));
        assertEquals(ESVOTreeShape.of(input).voxels(), ESVOTreeShape.of(output).voxels());
    }

    @Test
    void anOptimizedTreeWithFarPointersCastsTheSameRays(@TempDir Path dir) throws Exception {
        var input = TreeRays.block(4, 60, 6);
        assertTrue(input.getFarPointers().length > 0, "the input needs the far-pointer table");
        var output = roundTrip(input, dir);

        assertTrue(output.getFarPointers().length > 0, "the output keeps its far pointers");
        assertTrue(lastOutput.contains("not changed: the nodes are already in depth-first order"), lastOutput);
        assertTrue(TreeRays.assertSameRays(input, output, RAYS, 2L) > 300);
        assertEquals(TreeRays.voxels(input), TreeRays.voxels(output));
    }

    @Test
    void aBreadthFirstTreeWithOrphansIsLaidOutAgainAndLosesTheOrphans(@TempDir Path dir) throws Exception {
        var source = TreeRays.sphere(11f, 5);
        var input = breadthFirstWithOrphans(source, 40);
        assertEquals(40, ESVOTreeShape.of(input).orphaned());
        TreeRays.assertSameRays(source, input, 800, 3L);   // the test's own layout reads like the source

        var output = roundTrip(input, dir);

        assertTrue(lastOutput.contains("Removed 40 orphaned nodes"), lastOutput);
        assertTrue(lastOutput.contains("Laid out"), "the breadth-first order is laid out again:\n" + lastOutput);
        assertEquals(0, ESVOTreeShape.of(output).orphaned(), "no orphan is left");
        assertEquals(ESVOTreeShape.of(source).reachable(), output.getNodeCount());
        assertTrue(TreeRays.assertSameRays(source, output, RAYS, 4L) > 300);
        assertEquals(TreeRays.voxels(source), TreeRays.voxels(output));
    }

    @Test
    void anOrphanInFrontOfATreeWithFarPointersIsRemovedAndTheFarPointersAreWrittenAgain(@TempDir Path dir) throws Exception {
        var source = TreeRays.block(4, 60, 6);
        var shifted = new ESVOOctreeData(1 << 24);
        for (int index : source.getNodeIndices()) {
            var node = source.getNode(index);
            if (index == 0) {
                assertTrue(!node.isFar(), "the root points near");
                node = new ESVONodeUnified((byte) node.getLeafMask(), (byte) node.getChildMask(), false, node.getChildPtr() + 1,
                                           (byte) 0, 0);
            }
            shifted.setNode(index == 0 ? 0 : index + 1, node);
        }
        shifted.setNode(1, new ESVONodeUnified((byte) 0, (byte) 0x0F, false, 1, (byte) 0, 0));   // the orphan
        shifted.setFarPointers(source.getFarPointers());
        shifted.updateStatistics();
        assertEquals(1, ESVOTreeShape.of(shifted).orphaned());
        assertEquals(0, ESVOTreeShape.of(shifted).invalidEdges(), "the shifted tree reads like the source");

        var output = roundTrip(shifted, dir);

        assertEquals(source.getNodeCount(), output.getNodeCount());
        assertEquals(source.getFarPointers().length, output.getFarPointers().length, "the same far pointers");
        assertTrue(TreeRays.assertSameRays(source, output, RAYS, 5L) > 300);
        assertEquals(TreeRays.voxels(source), TreeRays.voxels(output));
    }

    @Test
    void theOutputCarriesTheDepthAndTheCountsOfTheTree(@TempDir Path dir) throws Exception {
        var input = TreeRays.block(8, 24, 5);
        var output = roundTrip(input, dir);

        var shape = ESVOTreeShape.of(output);
        assertEquals(5, output.maxDepth());
        assertEquals(shape.voxels(), output.leafCount());
        assertEquals(shape.interior(), output.internalCount());
    }

    /**
     * A tree whose root names a child that is not a node: the passes leave it as it is and say why, and the writer then
     * refuses it, because the file would say the nodes are in the unified layout and they are not. No output file is made.
     * (Before the writer checked, the command copied such a tree into a version-3 file.)
     */
    @Test
    void aTreeThatIsNotATreeIsLeftAsItIsWithTheReasonAndNotWritten(@TempDir Path dir) throws Exception {
        var input = TreeRays.block(8, 24, 5);
        // the root names a child that is not a node
        var root = input.getNode(0);
        var in = dir.resolve("bad.esvo");
        var out = dir.resolve("bad-out.esvo");
        TreeRays.writeWithRoot(input, new ESVONodeUnified((byte) root.getLeafMask(), (byte) root.getChildMask(), false, 9000,
                                                          (byte) 0, 0), in);

        var captured = new ByteArrayOutputStream();
        var original = System.out;
        System.setOut(new PrintStream(captured, true));
        IllegalArgumentException refused;
        try {
            refused = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> ESVOOptimizeMode.optimizeFile(config(in, out)));
        } finally {
            System.setOut(original);
        }
        var printed = captured.toString();

        assertTrue(printed.contains("not changed"), "the output says a pass left the tree as it is:\n" + printed);
        assertTrue(printed.contains("child that is not a node"), "and why:\n" + printed);
        assertTrue(refused.getMessage().contains("unified layout"), refused.getMessage());
        org.junit.jupiter.api.Assertions.assertFalse(java.nio.file.Files.exists(out), "no output is written for a tree that is not a tree");
    }

    /** The tree of {@code source} in breadth-first order, with {@code orphans} unreachable nodes at the end. */
    private static ESVOOctreeData breadthFirstWithOrphans(ESVOOctreeData source, int orphans) {
        var order = new java.util.ArrayList<Integer>();      // old indices in the new order
        var newIndex = new java.util.HashMap<Integer, Integer>();
        var firstChild = new java.util.HashMap<Integer, Integer>(); // old node -> new index of its first child
        var queue = new ArrayDeque<Integer>();
        order.add(0);
        newIndex.put(0, 0);
        queue.add(0);
        while (!queue.isEmpty()) {
            int old = queue.poll();
            var node = source.getNode(old);
            boolean first = true;
            for (int slot = 0; slot < 8; slot++) {
                int child = ESVOTreeShape.childIndex(source, node, old, slot);
                if (child < 0) {
                    continue;
                }
                if (first) {
                    firstChild.put(old, order.size());
                    first = false;
                }
                newIndex.put(child, order.size());
                order.add(child);
                queue.add(child);
            }
        }
        var data = new ESVOOctreeData(1 << 24);
        var far = new java.util.ArrayList<Integer>();
        for (int i = 0; i < order.size(); i++) {
            var node = source.getNode(order.get(i));
            if (node.getChildMask() == 0) {
                data.setNode(i, node);
                continue;
            }
            int offset = firstChild.get(order.get(i)) - i;
            boolean isFar = offset > 16383;
            int ptr = offset;
            if (isFar) {
                ptr = far.size();
                far.add(offset);
            }
            data.setNode(i, new ESVONodeUnified((byte) node.getLeafMask(), (byte) node.getChildMask(), isFar, ptr,
                                                (byte) node.getContourMask(), node.getContourPtr()));
        }
        for (int i = 0; i < orphans; i++) {
            data.setNode(order.size() + i, new ESVONodeUnified((byte) 0, (byte) 0x0F, false, 1, (byte) 0, 0));
        }
        data.setFarPointers(far.stream().mapToInt(Integer::intValue).toArray());
        data.updateStatistics();
        return data;
    }

    // ------------------------------------------------------------------------------------------------------------
    // A chain too deep for the format, and the 14-bit pointer's edge
    // ------------------------------------------------------------------------------------------------------------

    /** A chain of {@code length} nodes, each with one child in slot 0 at the next index; the last is a voxel. */
    private static ESVOOctreeData chain(int length) {
        var data = new ESVOOctreeData(1 << 24);
        for (int i = 0; i < length - 1; i++) {
            data.setNode(i, new ESVONodeUnified((byte) 0, (byte) 1, false, 1, (byte) 0, 0));
        }
        data.setNode(length - 1, new ESVONodeUnified((byte) 0xFF, (byte) 0, false, 0, (byte) 0, 0));
        data.updateStatistics();
        return data;
    }

    @Test
    void aChainFiftyThousandDeepIsReturnedAsItIsWithTheReasonAndNoStackOverflow(@TempDir Path dir) throws Exception {
        var input = chain(50_000);
        assertEquals(49_999, ESVOTreeShape.of(input).depth());

        var printed = captured(() -> {
            var same = ESVOOptimizeMode.layOutDepthFirst(input);
            org.junit.jupiter.api.Assertions.assertSame(input, same, "the chain is returned as it is");
        });
        assertTrue(printed.contains("not changed") && printed.contains("49999 levels deep"), printed);
        assertTrue(printed.contains("at most " + ESVOTreeShape.MAX_DEPTH), printed);

        // and through the command, file in and file out
        var in = dir.resolve("chain.esvo");
        var out = dir.resolve("chain-out.esvo");
        new ESVOSerializer().serialize(input, in);
        run(config(in, out));
        assertEquals(50_000, new ESVODeserializer().deserialize(out).getNodeCount());
        assertTrue(lastOutput.contains("levels deep"), lastOutput);
    }

    private static String captured(org.junit.jupiter.api.function.Executable action) throws Exception {
        var captured = new ByteArrayOutputStream();
        var original = System.out;
        System.setOut(new PrintStream(captured, true));
        try {
            action.execute();
        } catch (Throwable t) {
            throw t instanceof Exception e ? e : new RuntimeException(t);
        } finally {
            System.setOut(original);
        }
        return captured.toString();
    }

    /** A logical tree: only the shape of it matters. */
    private static final class Logical {
        final java.util.List<Logical> kids = new java.util.ArrayList<>();
    }

    /** A tree of at most seven levels with exactly {@code descendants} nodes below its root. */
    private static Logical subtree(int descendants) {
        var node = new Logical();
        if (descendants == 0) {
            return node;
        }
        int kids = Math.min(8, descendants);
        int rest = descendants - kids;
        for (int i = 0; i < kids; i++) {
            node.kids.add(subtree(rest / kids + (i < rest % kids ? 1 : 0)));
        }
        return node;
    }

    /** The root, two children A and B; A has {@code below} descendants and B has three voxels. */
    private static Logical twoSubtrees(int below) {
        var root = new Logical();
        root.kids.add(subtree(below));
        var b = new Logical();
        for (int i = 0; i < 3; i++) {
            b.kids.add(new Logical());
        }
        root.kids.add(b);
        return root;
    }

    /** The logical tree as nodes, in breadth-first (or depth-first) order, near pointers where they fit, far ones where not. */
    private static ESVOOctreeData emit(Logical root, boolean depthFirst) {
        var order = new java.util.ArrayList<Logical>();
        var firstChild = new java.util.IdentityHashMap<Logical, Integer>();
        var pending = new ArrayDeque<Logical>();
        order.add(root);
        pending.add(root);
        while (!pending.isEmpty()) {
            var node = depthFirst ? pending.removeLast() : pending.removeFirst();
            if (node.kids.isEmpty()) {
                continue;
            }
            firstChild.put(node, order.size());
            order.addAll(node.kids);
            if (depthFirst) {
                for (int i = node.kids.size() - 1; i >= 0; i--) {
                    pending.addLast(node.kids.get(i));
                }
            } else {
                pending.addAll(node.kids);
            }
        }
        var indexOf = new java.util.IdentityHashMap<Logical, Integer>();
        for (int i = 0; i < order.size(); i++) {
            indexOf.put(order.get(i), i);
        }
        var data = new ESVOOctreeData(1 << 24);
        var far = new java.util.ArrayList<Integer>();
        for (int i = 0; i < order.size(); i++) {
            var node = order.get(i);
            if (node.kids.isEmpty()) {
                data.setNode(i, new ESVONodeUnified((byte) 0xFF, (byte) 0, false, 0, (byte) 0, 0));
                continue;
            }
            int childMask = (1 << node.kids.size()) - 1, leafMask = 0;
            for (int k = 0; k < node.kids.size(); k++) {
                leafMask |= node.kids.get(k).kids.isEmpty() ? 1 << k : 0;
            }
            int offset = firstChild.get(node) - i;
            boolean isFar = offset > 16383;
            int pointer = offset;
            if (isFar) {
                pointer = far.size();
                far.add(offset);
            }
            data.setNode(i, new ESVONodeUnified((byte) leafMask, (byte) childMask, isFar, pointer, (byte) 0, 0));
        }
        data.setFarPointers(far.stream().mapToInt(Integer::intValue).toArray());
        data.updateStatistics();
        return data;
    }

    /** The tree as the masks met on a depth-first walk, and where each node's children are (a far pointer or not). */
    private static String signature(ESVOOctreeData data) {
        var out = new StringBuilder();
        var stack = new ArrayDeque<Integer>();
        stack.push(0);
        while (!stack.isEmpty()) {
            int at = stack.pop();
            var node = data.getNode(at);
            out.append(node.getLeafMask()).append('/').append(node.getChildMask()).append(' ');
            for (int slot = 7; slot >= 0; slot--) {
                int child = ESVOTreeShape.childIndex(data, node, at, slot);
                if (child >= 0) {
                    stack.push(child);
                }
            }
        }
        return out.toString();
    }

    /** The node B of the two-subtree tree is at index 2 in both orders. */
    private static ESVONodeUnified nodeB(ESVOOctreeData data) {
        return data.getNode(2);
    }

    @Test
    void anOffsetOf16383StaysInTheNodeAndOneOf16384GoesToTheFarTable() {
        // B's children come after the 16382 (or 16383) nodes below A, so B's offset is below + 1
        var near = emit(twoSubtrees(16382), false);
        var far = emit(twoSubtrees(16383), false);
        var nearOut = ESVOOptimizeMode.layOutDepthFirst(near);
        var farOut = ESVOOptimizeMode.layOutDepthFirst(far);

        assertEquals(signature(near), signature(nearOut), "the tree is the same");
        assertEquals(signature(far), signature(farOut), "the tree is the same");
        assertEquals(16383, nodeB(nearOut).getChildPtr(), "B's first child is 16383 away");
        assertTrue(!nodeB(nearOut).isFar(), "16383 fits the 14 bits");
        assertEquals(16384, farOut.getFarPointers()[nodeB(farOut).getChildPtr()], "B's first child is 16384 away");
        assertTrue(nodeB(farOut).isFar(), "16384 does not");
    }

    @Test
    void aFarPointerTreeIsRewrittenAndAFullFarTableIsRefusedWithTheReason() throws Exception {
        var input = emit(twoSubtrees(40_000), false);
        int inputFar = input.getFarPointers().length;
        assertTrue(inputFar > 0);

        var printed = new String[1];
        ESVOOctreeData output = null;
        var capture = new ByteArrayOutputStream();
        var original = System.out;
        System.setOut(new PrintStream(capture, true));
        try {
            output = ESVOOptimizeMode.layOutDepthFirst(input);
        } finally {
            System.setOut(original);
        }
        printed[0] = capture.toString();
        assertTrue(printed[0].contains("Laid out"), "the far-pointer tree is rewritten, not 'already depth first':\n" + printed[0]);
        assertTrue(output != input && output.getFarPointers().length < inputFar, "and needs fewer far pointers than breadth first did");
        assertEquals(signature(input), signature(output));

        var refused = captured(() -> org.junit.jupiter.api.Assertions.assertSame(input, ESVOOptimizeMode.layOutDepthFirst(input, 0)));
        assertTrue(refused.contains("not changed") && refused.contains("more than 0 far pointers"), refused);
    }
}
