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

import com.hellblazer.luciferase.esvo.core.ESVORay;
import com.hellblazer.luciferase.esvo.core.ESVOTraversal;
import com.hellblazer.luciferase.esvo.core.OctreeBuilder;
import com.hellblazer.luciferase.esvo.io.ESVOSerializer;
import com.hellblazer.luciferase.esvt.builder.ContourFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.vecmath.Vector3f;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The two ESVO modes that cast rays on the CPU read a tree {@link OctreeBuilder} wrote, in the one layout
 * {@link ESVOTraversal} reads (Luciferase-r8jrw). Before, the benchmark converted the nodes with a layout of its own
 * and the AO mode used eight nodes with child mask 0, so every ray hit at the root.
 */
class ESVOModesTreeTest {

    /** A ray along +z at (x, y), from z = -1 to z = 1: the span of a ray is t in [0,1], so the direction is 2 long. */
    private static ESVORay alongZ(float x, float y) {
        return new ESVORay(x, y, -1.0f, 0.0f, 0.0f, 2.0f);
    }

    @Test
    void theAmbientTreeIsHitWhereTheVoxelsAreAndMissedElsewhere() {
        // Level 3 is an 8 x 8 x 8 grid: voxel (1,1,1) is [0.125,0.25)^3 and (6,6,6) is [0.75,0.875)^3
        var points = List.of(new Vector3f(0.15f, 0.15f, 0.15f), new Vector3f(0.8f, 0.8f, 0.8f));
        var tree = ESVOAmbientMode.buildTree(points, ESVOAmbientMode.aoLevel(4));
        assertEquals(3, ESVOAmbientMode.aoLevel(4));

        assertTrue(ESVOTraversal.castRay(alongZ(0.2f, 0.2f), tree).hit, "a ray through the voxel at (1,1,1) hits");
        assertTrue(ESVOTraversal.castRay(alongZ(0.8f, 0.8f), tree).hit, "a ray through the voxel at (6,6,6) hits");
        assertFalse(ESVOTraversal.castRay(alongZ(0.5f, 0.5f), tree).hit, "a ray through empty space between them misses");
        assertFalse(ESVOTraversal.castRay(alongZ(0.2f, 0.8f), tree).hit, "a ray through a column without voxels misses");
        assertFalse(ESVOTraversal.castRay(alongZ(1.5f, 0.5f), tree).hit, "a ray beside the octree misses");
        assertFalse(ESVOTraversal.castRay(new ESVORay(0.2f, -1.0f, -2.0f, 0.0f, 2.0f, 0.0f), tree).hit,
                    "a ray that never enters the octree misses");
    }

    @Test
    void anAmbientTreeOfNoVoxelsMissesEveryRay() {
        var tree = ESVOAmbientMode.buildTree(List.of(), 3);
        assertFalse(ESVOTraversal.castRay(alongZ(0.5f, 0.5f), tree).hit);
    }

    @Test
    void pointsOnTheUpperBoundaryAreClampedIntoTheLastVoxel() {
        var tree = ESVOAmbientMode.buildTree(List.of(new Vector3f(1.0f, 1.0f, 1.0f)), 3);
        assertTrue(ESVOTraversal.castRay(alongZ(0.9f, 0.9f), tree).hit, "the voxel at (7,7,7) is [0.875,1)^3");
        assertFalse(ESVOTraversal.castRay(alongZ(0.5f, 0.5f), tree).hit);
    }

    @Test
    void theBenchmarkReadsAFileTheBuilderWroteAndAMissingRayMisses(@TempDir Path dir) throws Exception {
        var file = dir.resolve("block.esvo");
        try (var builder = new OctreeBuilder(5); var serializer = new ESVOSerializer()) {
            serializer.serialize(builder.buildFromVoxels(ContourFixtures.block(8, 24, 8, 24, 8, 24), 5), file);
        }
        var tree = ESVOBenchmarkMode.loadOctree(file.toString());

        assertTrue(ESVOTraversal.castRay(alongZ(0.5f, 0.5f), tree).hit, "a ray into the block [0.25,0.75]^3 hits");
        assertFalse(ESVOTraversal.castRay(alongZ(0.1f, 0.5f), tree).hit, "a ray beside the block misses");
        assertFalse(ESVOTraversal.castRay(alongZ(0.5f, 0.9f), tree).hit, "a ray above the block misses");
        assertFalse(ESVOTraversal.castRay(alongZ(1.5f, 0.5f), tree).hit, "a ray beside the octree misses");
    }

    @Test
    void theBenchmarkReadsFarPointersFromTheFile(@TempDir Path dir) throws Exception {
        var file = dir.resolve("far.esvo");
        int far;
        try (var builder = new OctreeBuilder(6); var serializer = new ESVOSerializer()) {
            var data = builder.buildFromVoxels(ContourFixtures.block(4, 60, 4, 60, 4, 60), 6);
            far = data.getFarPointers().length;
            serializer.serialize(data, file);
        }
        assertTrue(far > 0, "the tree uses far pointers");
        var tree = ESVOBenchmarkMode.loadOctree(file.toString());
        assertEquals(far, tree.farPointers().length, "the far-pointer table is read back");

        assertTrue(ESVOTraversal.castRay(alongZ(0.5f, 0.5f), tree).hit);
        assertTrue(ESVOTraversal.castRay(alongZ(0.2f, 0.8f), tree).hit);
        assertFalse(ESVOTraversal.castRay(alongZ(0.03f, 0.5f), tree).hit, "[0, 4/64) is outside the block");
        assertFalse(ESVOTraversal.castRay(alongZ(0.5f, 0.97f), tree).hit);
    }
}
