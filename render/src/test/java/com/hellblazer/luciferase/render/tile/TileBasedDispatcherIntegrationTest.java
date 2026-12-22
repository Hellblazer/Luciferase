package com.hellblazer.luciferase.render.tile;

import com.hellblazer.luciferase.esvo.core.ESVONodeUnified;
import com.hellblazer.luciferase.esvo.dag.DAGOctreeData;
import com.hellblazer.luciferase.esvo.gpu.DAGOpenCLRenderer;
import com.hellblazer.luciferase.sparse.core.PointerAddressingMode;
import com.hellblazer.luciferase.sparse.gpu.AbstractOpenCLRenderer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for tile-based dispatcher with DAGOpenCLRenderer.
 * Tests end-to-end tile-based adaptive execution.
 *
 * Phase 5a.3 - Phase 3: DAGOpenCLRenderer Integration
 *
 * <p>Eight placeholder tests ({@code assertTrue(true)}) were deleted (Luciferase-nvfus): under tile dispatch
 * {@code executeKernel} throws {@code UnsupportedOperationException}, which {@code TileDispatchFailLoudTest}
 * pins, and tile counts and edge tiles are covered by {@code TileConfigurationTest} and
 * {@code TileCoherenceMapTest}.</p>
 */
class TileBasedDispatcherIntegrationTest {

    private DAGOpenCLRenderer renderer;
    private DAGOctreeData testDAG;
    private static final int FRAME_WIDTH = 256;
    private static final int FRAME_HEIGHT = 256;

    @BeforeEach
    void setUp() {
        // Skip where no OpenCL device exists (a CI runner, a lab host without a vendor ICD), found by the
        // probe the other GPU tests use, not by the CI variable: a developer machine with a device runs
        // the tests, a CI host with one would too (Luciferase-nvfus).
        Assumptions.assumeTrue(AbstractOpenCLRenderer.isOpenCLAvailable(),
                               "no OpenCL device available: DAGOpenCLRenderer cannot initialize");

        // Create minimal DAG for testing
        testDAG = createTestDAG();

        // Create renderer with tile dispatch enabled
        System.setProperty("ENABLE_TILE_DISPATCH", "true");
        renderer = new DAGOpenCLRenderer(FRAME_WIDTH, FRAME_HEIGHT);
    }

    @AfterEach
    void tearDown() {
        if (renderer != null) {
            renderer.dispose();
        }
        System.clearProperty("ENABLE_TILE_DISPATCH");
    }

    /**
     * Test #1: testTileDispatchEnabledWhenConfigured
     * Verify DAGOpenCLRenderer uses tile-based dispatch when enabled.
     */
    @Test
    void testTileDispatchEnabledWhenConfigured() {
        // Given: ENABLE_TILE_DISPATCH=true set in setUp()
        // When: Initialize renderer
        renderer.initialize();

        // Then: Tile dispatcher should be enabled
        assertTrue(renderer.isTileDispatchEnabled(), "Tile dispatch should be enabled");
        assertNotNull(renderer.getTileDispatcher(), "Tile dispatcher should be initialized");
    }

    /**
     * Test #10: testDisabledFallback
     * Verify renderer falls back to BeamTree when tile dispatch disabled.
     */
    @Test
    void testDisabledFallback() {
        // Given: ENABLE_TILE_DISPATCH=false (or not set)
        System.clearProperty("ENABLE_TILE_DISPATCH");
        var fallbackRenderer = new DAGOpenCLRenderer(FRAME_WIDTH, FRAME_HEIGHT);

        try {
            // When: Initialize renderer
            fallbackRenderer.initialize();

            // Then: Tile dispatcher not initialized
            assertFalse(fallbackRenderer.isTileDispatchEnabled(), "Tile dispatch should be disabled");
            assertNull(fallbackRenderer.getTileDispatcher(), "Tile dispatcher should be null");
        } finally {
            fallbackRenderer.dispose();
        }
    }

    /**
     * Helper: Create minimal test DAG with a few nodes.
     */
    private DAGOctreeData createTestDAG() {
        // Create a simple DAG with root + 8 children (absolute addressing)
        var nodes = new ESVONodeUnified[9];

        // Root node at index 0 with all 8 children present, pointer to child 1
        nodes[0] = new ESVONodeUnified((byte)0, (byte)0xFF, false, 1, (byte)0, 0);

        // 8 leaf children (no children, just leaf nodes)
        for (int i = 1; i < 9; i++) {
            nodes[i] = new ESVONodeUnified((byte)0xFF, (byte)0x00, false, 0, (byte)0, 0);
        }

        return new MockDAGOctreeData(nodes);
    }

    /**
     * Mock DAGOctreeData implementation for testing.
     */
    private static class MockDAGOctreeData implements DAGOctreeData {
        private final ESVONodeUnified[] nodes;

        MockDAGOctreeData(ESVONodeUnified[] nodes) {
            this.nodes = nodes;
        }

        @Override
        public ESVONodeUnified[] nodes() {
            return nodes;
        }

        @Override
        public int[] getChildPointers() {
            return new int[0];
        }

        @Override
        public int[] getPageBases() {
            return new int[1];
        }

        @Override
        public int[] getFarPointers() {
            return new int[0]; // No far pointers in simple test
        }

        @Override
        public com.hellblazer.luciferase.esvo.dag.DAGMetadata getMetadata() {
            return new com.hellblazer.luciferase.esvo.dag.DAGMetadata(
                nodes.length,    // uniqueNodeCount
                nodes.length,    // originalNodeCount
                1,               // maxDepth
                0,               // sharedSubtreeCount
                Map.of(),        // sharingByDepth
                java.time.Duration.ZERO,  // buildTime
                com.hellblazer.luciferase.esvo.dag.HashAlgorithm.SHA256,  // hashAlgorithm
                com.hellblazer.luciferase.esvo.dag.CompressionStrategy.BALANCED,  // strategy
                0L               // sourceHash
            );
        }

        @Override
        public float getCompressionRatio() {
            return 1.0f;
        }

        @Override
        public int nodeCount() {
            return nodes.length;
        }

        @Override
        public int maxDepth() {
            return 1;
        }

        @Override
        public int leafCount() {
            return 8;
        }

        @Override
        public int internalCount() {
            return 1;
        }

        @Override
        public int sizeInBytes() {
            return nodes.length * ESVONodeUnified.SIZE_BYTES;
        }

        @Override
        public java.nio.ByteBuffer nodesToByteBuffer() {
            var buffer = java.nio.ByteBuffer.allocateDirect(sizeInBytes())
                                           .order(java.nio.ByteOrder.nativeOrder());
            for (var node : nodes) {
                buffer.putInt(node.getChildDescriptor());
                buffer.putInt(node.getContourDescriptor());
            }
            buffer.flip();
            return buffer;
        }

        @Override
        public com.hellblazer.luciferase.sparse.core.CoordinateSpace getCoordinateSpace() {
            return com.hellblazer.luciferase.sparse.core.CoordinateSpace.UNIT_CUBE;
        }
    }
}
