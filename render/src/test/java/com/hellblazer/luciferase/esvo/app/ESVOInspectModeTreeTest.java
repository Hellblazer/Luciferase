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
import com.hellblazer.luciferase.esvo.core.OctreeBuilder;
import com.hellblazer.luciferase.esvo.core.TreeRays;
import com.hellblazer.luciferase.esvo.io.ESVOSerializer;
import com.hellblazer.luciferase.esvt.builder.ContourFixtures;
import com.hellblazer.luciferase.geometry.Point3i;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ESVOInspectMode} on files of trees {@code OctreeBuilder} wrote, against counts taken from the voxels that went
 * in (Luciferase-r8jrw). It converted the nodes to {@code ESVONode} with the child pointer as an absolute index and
 * walked {@code pointer + octant}, so on the 4,689-node block of {@code aBlockIsCountedFromItsVoxels} it reported 4,561 nodes
 * orphaned (measured on the code of 089d5688 for this test's tree) and an estimated, not counted, depth.
 */
class ESVOInspectModeTreeTest {

    private static String inspect(Path file) throws Exception {
        var config = new ESVOCommandLine.Config();
        config.inputFile = file.toString();
        var captured = new ByteArrayOutputStream();
        var original = System.out;
        var originalErr = System.err;
        var stream = new PrintStream(captured, true);
        System.setOut(stream);
        System.setErr(stream);
        try {
            ESVOInspectMode.inspectFile(config);
        } finally {
            System.setOut(original);
            System.setErr(originalErr);
        }
        return captured.toString();
    }

    /** The nodes of the tree of {@code voxels} at {@code depth}: one per distinct cell of every level above, one per voxel. */
    private static int interiorNodes(List<Point3i> voxels, int depth) {
        int count = 0;
        for (int level = 0; level < depth; level++) {
            var cells = new HashSet<Long>();
            for (var v : voxels) {
                int shift = depth - level;
                cells.add((long) (v.x >> shift) | ((long) (v.y >> shift) << 20) | ((long) (v.z >> shift) << 40));
            }
            count += cells.size();
        }
        return count;
    }

    private static void check(List<Point3i> voxels, int depth, Path dir, boolean expectFar) throws Exception {
        ESVOOctreeData data;
        try (var builder = new OctreeBuilder(depth)) {
            data = builder.buildFromVoxels(voxels, depth);
        }
        var file = dir.resolve("tree.esvo");
        new ESVOSerializer().serialize(data, file);

        var out = inspect(file);

        int interior = interiorNodes(voxels, depth);
        assertTrue(out.contains(String.format("Loaded octree: %d nodes", interior + voxels.size())), out);
        assertTrue(out.contains("Orphaned nodes: 0\n"), out);
        assertTrue(out.contains("Invalid pointers: 0\n"), out);
        assertTrue(out.contains("Reachable nodes: " + String.format("%,d", interior + voxels.size()) + "\n"), out);
        assertTrue(out.contains("Tree depth: " + depth + " levels\n"), out);
        assertTrue(out.contains("Interior nodes: " + String.format("%,d", interior) + "\n"), out);
        assertTrue(out.contains("Voxels: " + String.format("%,d", voxels.size()) + "\n"), out);
        assertTrue(out.contains("Voxel nodes: " + String.format("%,d", voxels.size()) + "\n"), out);
        assertTrue(out.contains("No structural errors found"), out);
        if (expectFar) {
            assertTrue(data.getFarPointers().length > 0);
            assertTrue(out.contains("Far pointers: " + String.format("%,d", data.getFarPointers().length) + " ("), out);
        }
        assertEquals(TreeRays.encode(voxels), TreeRays.voxels(data));
    }

    @Test
    void aBlockIsCountedFromItsVoxels(@TempDir Path dir) throws Exception {
        check(ContourFixtures.block(8, 24, 8, 24, 8, 24), 5, dir, false);
    }

    @Test
    void aSphereIsCountedFromItsVoxels(@TempDir Path dir) throws Exception {
        check(ContourFixtures.sphere(16, 16, 16, 11f), 5, dir, false);
    }

    @Test
    void aTreeWithFarPointersIsCountedFromItsVoxels(@TempDir Path dir) throws Exception {
        check(ContourFixtures.block(4, 60, 4, 60, 4, 60), 6, dir, true);
    }

    @Test
    void anOrphanAndAChildThatIsNotANodeAreReported(@TempDir Path dir) throws Exception {
        var data = TreeRays.block(8, 24, 5);
        int count = data.getNodeCount();
        data.setNode(count, new ESVONodeUnified((byte) 0, (byte) 0, false, 0, (byte) 0, 0));      // not reachable
        data.setNode(count + 1, new ESVONodeUnified((byte) 0, (byte) 0x03, false, 16000, (byte) 0, 0)); // names no nodes
        var file = dir.resolve("bad.esvo");
        new ESVOSerializer().serialize(data, file);

        var out = inspect(file);

        assertTrue(out.contains("Orphaned nodes: 2\n"), out);
        assertTrue(out.contains("Reachable nodes: " + String.format("%,d", count) + "\n"), out);
        assertTrue(out.contains("Invalid pointers: 0\n"), "the bad node is not reached, so its slots are not walked:\n" + out);
    }

    @Test
    void aChildThatIsNotANodeIsAnInvalidPointer(@TempDir Path dir) throws Exception {
        var data = TreeRays.block(8, 24, 5);
        var root = data.getNode(0);
        var file = dir.resolve("bad2.esvo");
        com.hellblazer.luciferase.esvo.core.TreeRays.writeWithRoot(data, new ESVONodeUnified((byte) root.getLeafMask(),
                                                                   (byte) root.getChildMask(), false, 9000, (byte) 0, 0), file);

        var out = inspect(file);

        assertTrue(out.contains("Invalid pointers: " + Integer.bitCount(root.getChildMask()) + "\n"), out);
        assertTrue(out.contains("Structural errors found"), out);
    }

    private static int status(Path file) {
        var config = new ESVOCommandLine.Config();
        config.inputFile = file.toString();
        var original = System.out;
        var originalErr = System.err;
        var sink = new PrintStream(new ByteArrayOutputStream(), true);
        System.setOut(sink);
        System.setErr(sink);
        try {
            return ESVOInspectMode.inspect(config);
        } finally {
            System.setOut(original);
            System.setErr(originalErr);
        }
    }

    @Test
    void aTreeWhoseMasksDisagreeIsAStructuralErrorAndTheCommandExitsNonZero(@TempDir Path dir) throws Exception {
        var good = TreeRays.block(8, 24, 5);
        var goodFile = dir.resolve("good.esvo");
        new ESVOSerializer().serialize(good, goodFile);
        assertEquals(0, status(goodFile), "a builder tree is clean");

        // the root's leaf mask claims a leaf in slot 7, where its child mask has no child: 0b10000001 against 0b00000001
        var data = TreeRays.block(8, 24, 5);
        var root = data.getNode(0);
        data.setNode(0, new ESVONodeUnified((byte) 0x81, (byte) 0x01, false, root.getChildPtr(), (byte) 0, 0));
        var bad = dir.resolve("masks.esvo");
        new ESVOSerializer().serialize(data, bad);

        var out = inspect(bad);
        assertTrue(out.contains("Mask mismatches: 1\n"), out);
        assertTrue(out.contains("Structural errors found: 1 nodes have masks that disagree"), out);
        assertEquals(1, status(bad), "the command exits with status 1");
    }

    @Test
    void aChildThatIsNotANodeMakesTheCommandExitNonZero(@TempDir Path dir) throws Exception {
        var data = TreeRays.block(8, 24, 5);
        var root = data.getNode(0);
        var file = dir.resolve("bad3.esvo");
        com.hellblazer.luciferase.esvo.core.TreeRays.writeWithRoot(data, new ESVONodeUnified((byte) root.getLeafMask(),
                                                                   (byte) root.getChildMask(), false, 9000, (byte) 0, 0), file);
        assertEquals(1, status(file));
    }

    @Test
    void validNodesSaysWhatItCounts(@TempDir Path dir) throws Exception {
        var data = TreeRays.block(8, 24, 5);
        var file = dir.resolve("count.esvo");
        new ESVOSerializer().serialize(data, file);
        var out = inspect(file);
        assertTrue(out.contains("Valid nodes (masks agree and every child slot names a node, counted over all nodes in the file): "
                                + String.format("%,d of %,d", data.getNodeCount(), data.getNodeCount())), out);
    }
}
