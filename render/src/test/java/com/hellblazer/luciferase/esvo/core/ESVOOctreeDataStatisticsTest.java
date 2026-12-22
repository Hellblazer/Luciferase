package com.hellblazer.luciferase.esvo.core;

import com.hellblazer.luciferase.esvo.io.ESVODeserializer;
import com.hellblazer.luciferase.esvo.io.ESVOSerializer;
import com.hellblazer.luciferase.esvt.builder.ContourFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

    /**
     * A tree the walk cannot follow all of: the depth is that of the part it can follow, and the data says so (a warning
     * naming the slots that lead nowhere), not a quiet 0 or a guess.
     */
    @Test
    void aTreeTheWalkCannotFollowReportsWhatItFollowedAndWhatItDidNot() {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(ESVOOctreeData.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            var broken = new ESVOOctreeData(1 << 10);
            broken.setNode(0, new ESVONodeUnified((byte) 0, (byte) 3, false, 1, (byte) 0, 0));    // children at 1 and 2: there is no 2
            broken.setNode(1, new ESVONodeUnified((byte) 0, (byte) 1, false, 5, (byte) 0, 0));    // and 1 leads to 6, which is no node either
            broken.updateStatistics();
            assertEquals(1, broken.maxDepth(), "the depth of what the walk reaches: the root and node 1");
            var warning = appender.list.stream().map(e -> e.getFormattedMessage()).filter(m -> m.contains("lead to no node")).findFirst();
            assertTrue(warning.isPresent(), "the data says what it could not follow");
            assertTrue(warning.get().contains("2 child slots"), warning.get());
        } finally {
            logger.detachAppender(appender);
        }
    }

    /** A sparse file may hold nodes and no node 0 and must still load (the serializer round-trips one): the data says it cannot measure. */
    @Test
    void aTreeWithNodesAndNoRootSaysItCannotMeasureTheDepth() {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(ESVOOctreeData.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            var data = new ESVOOctreeData(1 << 10);
            data.setNode(3, new ESVONodeUnified((byte) 0xFF, (byte) 0, false, 0, (byte) 0, 0));
            data.updateStatistics();
            assertEquals(0, data.maxDepth());
            var warning = appender.list.stream().map(e -> e.getFormattedMessage()).filter(m -> m.contains("no node 0")).findFirst();
            assertTrue(warning.isPresent(), "a 0 that is not a measurement is not quiet");
            assertTrue(warning.get().contains("maxDepth is left at 0"), warning.get());
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    void theShapeIsWalkedOncePerStateOfTheData() {
        var data = TreeRays.block(8, 24, 5);
        var first = ESVOTreeShape.of(data);
        assertTrue(first == ESVOTreeShape.of(data), "the same walk is returned while the data is as it was");
        assertTrue(first == data.shape());
        long before = data.modificationCount();

        data.setNode(0, data.getNode(0));
        assertTrue(data.modificationCount() > before, "setting a node is a change");
        var second = ESVOTreeShape.of(data);
        assertTrue(second != first, "and the next walk is a new one");
        assertEquals(first, second, "of the same tree, so with the same figures");

        data.setFarPointers(data.getFarPointers());
        assertTrue(ESVOTreeShape.of(data) != second, "the far-pointer table is part of the state");
        data.clear();
        assertEquals(0, ESVOTreeShape.of(data).nodes(), "an emptied tree has no nodes");
    }

    /**
     * A sparse file can hold a node at an index near 2^31, which a far pointer reaches; a bit set of that index is 256 MB
     * for one node. The walk puts the nodes seen in a hash set when the largest index is far above the node count, and
     * gives the figures it gives with the bit set.
     */
    @Test
    void aFarPointerToAnIndexNearTwoToThe31DoesNotAllocateABitSetOfThatSize() {
        var data = new ESVOOctreeData(1 << 10);
        int far = Integer.MAX_VALUE - 5;
        data.setFarPointers(new int[] { far });
        data.setNode(0, new ESVONodeUnified((byte) 0, (byte) 1, true, 0, (byte) 0, 0));          // its child is at 0 + far
        data.setNode(far, new ESVONodeUnified((byte) 0xFF, (byte) 0, false, 0, (byte) 0, 0));
        assertFalse(ESVOTreeShape.usesBitSet(data, ESVOTreeShape.DENSE_FACTOR), "two nodes, the largest index 2^31 - 6");
        long before = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
        var shape = ESVOTreeShape.walk(data);
        assertEquals(2, shape.reachable(), "the walk reaches both");
        assertEquals(1, shape.depth());
        assertEquals(0, shape.invalidEdges());
        assertEquals(1, shape.terminal());
        // not a bit set of 2^31 bits (256 MB): the walk of two nodes allocated a small amount
        long after = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
        assertTrue(after - before < 64L * 1024 * 1024, "heap grew by " + (after - before));

        // a dense tree still takes the bit set, and both give the same figures
        var block = TreeRays.block(8, 24, 5);
        assertTrue(ESVOTreeShape.usesBitSet(block, ESVOTreeShape.DENSE_FACTOR));
        assertEquals(ESVOTreeShape.walk(block, ESVOTreeShape.DENSE_FACTOR), ESVOTreeShape.walk(block, -1_000_000),
                     "the hash set (a factor so small that the bit set is refused) gives the same figures as the bit set");
    }
}
