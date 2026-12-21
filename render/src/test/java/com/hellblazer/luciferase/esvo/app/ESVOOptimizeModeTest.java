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

    @Test
    void aTreeThatIsNotATreeIsReturnedAsItIsWithTheReason(@TempDir Path dir) throws Exception {
        var input = TreeRays.block(8, 24, 5);
        // the root names a child that is not a node
        var root = input.getNode(0);
        input.setNode(0, new ESVONodeUnified((byte) root.getLeafMask(), (byte) root.getChildMask(), false, 9000,
                                             (byte) 0, 0));
        var in = dir.resolve("bad.esvo");
        var out = dir.resolve("bad-out.esvo");
        new ESVOSerializer().serialize(input, in);

        var printed = run(config(in, out));

        var output = new ESVODeserializer().deserialize(out);
        assertEquals(input.getNodeCount(), output.getNodeCount(), "no node is dropped from a tree the passes cannot read");
        assertTrue(printed.contains("not changed"), "the output says a pass left the tree as it is:\n" + printed);
        assertTrue(printed.contains("child that is not a node"), "and why:\n" + printed);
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
}
