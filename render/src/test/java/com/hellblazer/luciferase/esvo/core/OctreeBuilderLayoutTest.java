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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The tree {@link OctreeBuilder#buildFromVoxels} writes holds the voxels it was given and no others, when it is read
 * the way the encoder defines ({@link ESVONodeUnified#getChildIndex}: the child in slot c of a node is at
 * node + childPtr + the number of children below c). The indices used to follow the HashMap's iteration order, so the
 * children of different nodes interleaved and a reader landed on other nodes' children: on the 4096-voxel block below,
 * 2048 voxels were missing and 1848 were extra (Luciferase-r8jrw).
 */
class OctreeBuilderLayoutTest {

    private static final int DEPTH = 5;

    /** The voxels a depth-first reader finds, as "x,y,z" at the depth of the tree. */
    private static Set<String> decode(ESVONodeUnified[] nodes) {
        var found = new HashSet<String>();
        walk(nodes, 0, 0, 0, 0, 0, found);
        return found;
    }

    private static void walk(ESVONodeUnified[] nodes, int index, int level, int x, int y, int z, Set<String> found) {
        var node = nodes[index];
        for (int slot = 0; slot < 8; slot++) {
            if (!node.hasChild(slot)) {
                continue;
            }
            int cx = x * 2 + (slot & 1), cy = y * 2 + ((slot >> 1) & 1), cz = z * 2 + ((slot >> 2) & 1);
            if (node.isChildLeaf(slot)) {
                assertEquals(DEPTH, level + 1, "leaves are at the depth of the tree");
                found.add(cx + "," + cy + "," + cz);
            } else {
                walk(nodes, node.getChildIndex(slot, index), level + 1, cx, cy, cz, found);
            }
        }
    }

    private static Set<String> keys(List<Point3i> voxels) {
        var keys = new HashSet<String>();
        voxels.forEach(v -> keys.add(v.x + "," + v.y + "," + v.z));
        return keys;
    }

    private static void assertRoundTrip(List<Point3i> voxels) {
        try (var builder = new OctreeBuilder(DEPTH)) {
            var data = builder.buildFromVoxels(voxels, DEPTH);
            assertTrue(data.getFarPointers() == null || data.getFarPointers().length == 0, "these trees need no far pointers");
            var expected = keys(voxels);
            var found = decode(data.nodes());
            var missing = new HashSet<>(expected);
            missing.removeAll(found);
            var extra = new HashSet<>(found);
            extra.removeAll(expected);
            assertEquals(0, missing.size(), "voxels the tree lost: " + missing.size());
            assertEquals(0, extra.size(), "voxels the tree invented: " + extra.size());
            assertEquals(expected.size(), found.size());
        }
    }

    @Test
    void aSolidBlockDecodesToItsVoxels() {
        assertRoundTrip(ContourFixtures.block(8, 24, 8, 24, 8, 24));
    }

    @Test
    void aSphereDecodesToItsVoxels() {
        assertRoundTrip(ContourFixtures.sphere(16, 16, 16, 10f));
    }

    @Test
    void aSparseScatterDecodesToItsVoxels() {
        // Voxels far apart, so that most nodes have one or two children
        assertRoundTrip(List.of(new Point3i(0, 0, 0), new Point3i(31, 31, 31), new Point3i(5, 17, 29), new Point3i(6, 17, 29),
                                new Point3i(30, 1, 2), new Point3i(12, 12, 12)));
    }
}
