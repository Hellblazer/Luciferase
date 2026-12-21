package com.hellblazer.luciferase.esvo.core;

import com.hellblazer.luciferase.esvo.io.ESVODeserializer;
import com.hellblazer.luciferase.esvo.io.ESVOSerializer;
import com.hellblazer.luciferase.esvt.builder.ContourFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ESVOOctreeData#updateStatistics} reads the depth of the tree from the tree (Luciferase-r8jrw). It estimated
 * {@code ceil(log8(node count))}, which is below the real depth of a sparse tree: a plate of 200 x 200 x 2 voxels at depth 12 is
 * about 50 000 nodes, which that formula calls depth 6. The OpenCL kernel treats a node at {@code maxDepth} as a leaf, so a renderer
 * that took its depth from such data stopped 9 levels above the voxels and showed nothing.
 */
class ESVOOctreeDataStatisticsTest {

    /** A plate of 200 x 200 x 2 voxels in the middle of a tree of 12 levels: a sparse, deep tree. */
    private static ESVOOctreeData sparseDeep() {
        try (var builder = new OctreeBuilder(12)) {
            return builder.buildFromVoxels(ContourFixtures.block(1948, 2148, 1948, 2148, 2047, 2049), 12);
        }
    }

    @Test
    void theDepthOfASparseDeepTreeIsItsLevelsNotTheLogOfItsNodeCount() {
        var data = sparseDeep();
        int nodes = data.getNodeCount();
        int estimate = (int) Math.ceil(Math.log(nodes) / Math.log(8));
        assertTrue(estimate < 12, "the old estimate for " + nodes + " nodes is " + estimate + ", below the 12 levels of the tree");
        data.setMaxDepth(0);
        data.updateStatistics();
        assertEquals(12, data.maxDepth(), "the depth read from the tree");
        assertEquals(200 * 200 * 2, data.leafCount(), "the voxels");
    }

    @Test
    void aDeserializedTreeKnowsItsDepth(@TempDir Path dir) throws Exception {
        var data = sparseDeep();
        var file = dir.resolve("deep.esvo");
        new ESVOSerializer().serialize(data, file);
        var read = new ESVODeserializer().deserialize(file);
        assertEquals(12, read.maxDepth(), "the file stores no depth; it is read from the tree");
        assertEquals(data.getNodeCount(), read.getNodeCount());
    }

    @Test
    void aBlockAndAnEmptyTree() {
        try (var builder = new OctreeBuilder(5)) {
            var block = builder.buildFromVoxels(ContourFixtures.block(8, 24, 8, 24, 8, 24), 5);
            block.updateStatistics();
            assertEquals(5, block.maxDepth());
            var empty = builder.buildFromVoxels(List.of(), 5);
            empty.updateStatistics();
            assertEquals(0, empty.maxDepth(), "no node below the root");
        }
        var none = new ESVOOctreeData(64);
        none.updateStatistics();
        assertEquals(0, none.maxDepth());
    }
}
