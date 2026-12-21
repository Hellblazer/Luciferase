/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.esvo.core;

import com.hellblazer.luciferase.esvt.builder.ContourFixtures;
import com.hellblazer.luciferase.geometry.Point3i;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The tree {@link OctreeBuilder#buildFromVoxels} writes holds the voxels it was given and no others, when it is read
 * the way the encoder defines ({@link ESVONodeUnified#getChildIndex}: the child in slot c of a node is at
 * node + childPtr + the number of children below c, through the far-pointer table when the node has the far flag).
 *
 * <p>The indices used to follow the HashMap's iteration order, so the children of different nodes interleaved and a
 * reader landed on other nodes' children: on the 4096-voxel block below, 2048 voxels were missing and 1848 were extra.
 * They then followed the levels, which put a node a level's width from its children: a 64 x 64 x 64 block at depth 6
 * needed more far pointers than the 14-bit index addresses and the builder threw (Luciferase-r8jrw). The groups of
 * children are laid out depth first now, and the same block needs {@value #FAR_POINTERS_OF_THE_FULL_BLOCK} far pointers.
 */
class OctreeBuilderLayoutTest {

    /** The far pointers of the 64 x 64 x 64 block at depth 6 with the depth-first layout. */
    static final int FAR_POINTERS_OF_THE_FULL_BLOCK = 39;

    /** The voxels a depth-first reader finds, as x | y << 16 | z << 32 at the depth of the tree. */
    private static Set<Long> decode(ESVOOctreeData data, int depth) {
        var found = new HashSet<Long>();
        walk(data.nodes(), data.getFarPointers(), depth, 0, 0, 0, 0, 0, found);
        return found;
    }

    private static void walk(ESVONodeUnified[] nodes, int[] farPointers, int depth, int index, int level, int x, int y, int z,
                             Set<Long> found) {
        var node = nodes[index];
        for (int slot = 0; slot < 8; slot++) {
            if (!node.hasChild(slot)) {
                continue;
            }
            int cx = x * 2 + (slot & 1), cy = y * 2 + ((slot >> 1) & 1), cz = z * 2 + ((slot >> 2) & 1);
            if (node.isChildLeaf(slot)) {
                assertEquals(depth, level + 1, "leaves are at the depth of the tree");
                found.add(key(cx, cy, cz));
            } else {
                walk(nodes, farPointers, depth, node.getChildIndex(slot, index, farPointers), level + 1, cx, cy, cz, found);
            }
        }
    }

    private static long key(int x, int y, int z) {
        return (long) x | ((long) y << 16) | ((long) z << 32);
    }

    private static Set<Long> keys(List<Point3i> voxels) {
        var keys = new HashSet<Long>();
        voxels.forEach(v -> keys.add(key(v.x, v.y, v.z)));
        return keys;
    }

    private static ESVOOctreeData assertRoundTrip(List<Point3i> voxels, int depth) {
        try (var builder = new OctreeBuilder(depth)) {
            var data = builder.buildFromVoxels(voxels, depth);
            var expected = keys(voxels);
            var found = decode(data, depth);
            var missing = new HashSet<>(expected);
            missing.removeAll(found);
            var extra = new HashSet<>(found);
            extra.removeAll(expected);
            assertEquals(0, missing.size(), "voxels the tree lost: " + missing.size());
            assertEquals(0, extra.size(), "voxels the tree invented: " + extra.size());
            assertEquals(expected.size(), found.size());
            return data;
        }
    }

    @Test
    void aSolidBlockDecodesToItsVoxels() {
        var data = assertRoundTrip(ContourFixtures.block(8, 24, 8, 24, 8, 24), 5);
        assertEquals(0, data.getFarPointers().length, "a tree this size needs no far pointers");
    }

    @Test
    void aSphereDecodesToItsVoxels() {
        assertRoundTrip(ContourFixtures.sphere(16, 16, 16, 10f), 5);
    }

    @Test
    void aSparseScatterDecodesToItsVoxels() {
        // Voxels far apart, so that most nodes have one or two children
        assertRoundTrip(List.of(new Point3i(0, 0, 0), new Point3i(31, 31, 31), new Point3i(5, 17, 29), new Point3i(6, 17, 29),
                                new Point3i(30, 1, 2), new Point3i(12, 12, 12)), 5);
    }

    @Test
    void theTreeCarriesItsDepthAndCounts() {
        // The header of a serialized tree holds these, and the browser viewer stops at maxDepth: a tree that says 0 is
        // drawn as one box over its whole region
        var voxels = ContourFixtures.block(8, 24, 8, 24, 8, 24);
        try (var builder = new OctreeBuilder(5)) {
            var data = builder.buildFromVoxels(voxels, 5);
            assertEquals(5, data.maxDepth());
            assertEquals(voxels.size(), data.leafCount(), "leaf voxels");
            assertEquals(data.getNodeCount(), data.internalCount() + data.leafCount(), "a voxel takes a slot, the rest have children");
        }
    }

    @Test
    void theRootIsNodeZeroAndHasChildren() {
        try (var builder = new OctreeBuilder(5)) {
            var data = builder.buildFromVoxels(ContourFixtures.sphere(16, 16, 16, 10f), 5);
            var root = data.getNode(0);
            assertTrue(root.getChildMask() != 0, "node 0 is the root and has children");
            assertEquals(0, root.getLeafMask(), "the root's children are not leaves at depth 5");
            assertFalse(data.getNodeIndices().length == 0);
            assertEquals(0, data.getNodeIndices()[0]);
        }
    }

    /**
     * A 64 x 64 x 64 block at depth 6 (262144 voxels, 299593 nodes) has levels wider than the 16383 offset a child
     * pointer holds, so nodes need far pointers. With a level-by-level layout it needed 16384 or more of them and the
     * builder threw; with the depth-first layout it needs 39. The tree decodes to its voxels through the far table.
     */
    @Test
    void aTreeThatNeedsFarPointersDecodesToItsVoxels() {
        var data = assertRoundTrip(ContourFixtures.block(0, 64, 0, 64, 0, 64), 6);
        int far = data.getFarPointers().length;
        assertEquals(FAR_POINTERS_OF_THE_FULL_BLOCK, far, "far pointers of the full block at depth 6");
        int nodesWithTheFlag = 0;
        for (var node : data.nodes()) {
            if (node.isFar()) {
                nodesWithTheFlag++;
            }
        }
        assertEquals(far, nodesWithTheFlag, "one table entry for each node with the far flag");
        for (var offset : data.getFarPointers()) {
            assertTrue(offset > 16383, "an entry is only used for an offset a child pointer cannot hold: " + offset);
        }
    }

    /**
     * The far-pointer cap is an argument of the package-private overload. The 64 x 64 x 64 block needs 39 entries: a cap
     * of 39 builds it and a cap of 38 does not, with a message that names the cap (the builder stops at the first entry past it, so
     * the message does not give the number the tree needs).
     */
    @Test
    void aTreeNeedingMoreFarPointersThanTheCapFailsWithTheCountAndTheCap() {
        var block = ContourFixtures.block(0, 64, 0, 64, 0, 64);
        try (var builder = new OctreeBuilder(6)) {
            assertEquals(FAR_POINTERS_OF_THE_FULL_BLOCK, builder.buildFromVoxels(block, 6, FAR_POINTERS_OF_THE_FULL_BLOCK)
                                                                .getFarPointers().length);
        }
        try (var builder = new OctreeBuilder(6)) {
            var e = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                                                                  () -> builder.buildFromVoxels(block, 6, 38));
            assertTrue(e.getMessage().startsWith("ESVO far-pointer table overflow: the tree needs more than 38 far pointers, "
                                                 + "the most the far-pointer table holds. The builder stopped at node "), e.getMessage());
        }
    }

    /** The public method builds with the cap the constant names, which is one below the 16384 entries 14 bits address. */
    @Test
    void theCapOfThePublicMethodIsTheFarIndexLimit() {
        assertEquals(16383, OctreeBuilder.MAX_FAR_POINTERS);
        try (var builder = new OctreeBuilder(3)) {
            builder.buildFromVoxels(ContourFixtures.block(0, 4, 0, 4, 0, 4), 3);
            assertEquals(OctreeBuilder.MAX_FAR_POINTERS, builder.farPointerCapOfTheLastBuild,
                         "buildFromVoxels(voxels, depth) passes the cap");
        }
    }
}
