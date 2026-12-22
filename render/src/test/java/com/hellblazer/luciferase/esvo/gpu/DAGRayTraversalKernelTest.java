/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.esvo.gpu;

import com.hellblazer.luciferase.esvo.core.ESVONodeUnified;
import com.hellblazer.luciferase.esvo.core.ESVOOctreeData;
import com.hellblazer.luciferase.esvo.dag.DAGBuilder;
import com.hellblazer.luciferase.esvo.dag.DAGOctreeData;
import com.hellblazer.luciferase.sparse.core.PointerAddressingMode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * F3.1: DAG Ray Traversal Kernel Architecture Tests - TDD Phase 1
 *
 * Tests DAG kernel compilation and structure (written FIRST - RED phase)
 * These tests validate kernel design before implementation.
 *
 * @author hal.hildebrand
 */
@DisplayName("F3.1: DAG Ray Traversal Kernel Architecture")
class DAGRayTraversalKernelTest {

    private DAGOpenCLRenderer renderer;
    private DAGOctreeData testDAG;

    /**
     * Create test DAG for kernel validation
     */
    private DAGOctreeData createTestDAG() {
        var octree = new ESVOOctreeData(1024);

        var root = new ESVONodeUnified();
        root.setValid(true);
        root.setChildMask(0xFF); // 8 children
        root.setChildPtr(1);
        octree.setNode(0, root);

        for (int i = 0; i < 8; i++) {
            var leaf = new ESVONodeUnified();
            leaf.setValid(true);
            leaf.setChildMask(0);
            octree.setNode(1 + i, leaf);
        }

        return DAGBuilder.from(octree).build();
    }

    /** The kernel source without its comments, so that no assertion here is satisfied by prose. */
    private String kernelCode() {
        return renderer.getKernelSource().replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//[^\n]*", "");
    }

    private static void assertContains(String code, String fragment) {
        assertTrue(code.contains(fragment), "the kernel should contain: " + fragment);
    }

    /**
     * TDD Test 1: Kernel source loads and can be parsed
     * Tests that dag_ray_traversal.cl exists and contains expected functions
     */
    @Test
    @DisplayName("DAG kernel compiles without GPU (syntax check only)")
    void testDAGKernelCompilesSyntax() {
        assertDoesNotThrow(() -> {
            renderer = new DAGOpenCLRenderer(512, 512);
            var code = kernelCode();
            // the two entry points the renderer creates kernels for
            assertContains(code, "__kernel void rayTraverseDAG(");
            assertContains(code, "__kernel void rayTraverseDAGBatch(");
        });
    }

    /**
     * TDD Test 2: Kernel contains required data structures
     * Validates kernel has DAGNode struct definition
     */
    @Test
    @DisplayName("DAG kernel contains required data structures")
    void testDAGKernelStructure() {
        assertDoesNotThrow(() -> {
            renderer = new DAGOpenCLRenderer(512, 512);
            var code = kernelCode();
            // the node is the two words the host uploads for each node
            assertTrue(code.matches("(?s).*typedef struct \\{\\s*uint childDescriptor;\\s*uint attributes;\\s*\\} DAGNode;.*"),
                       "DAGNode should be childDescriptor and attributes");
        });
    }

    /**
     * TDD Test 3: Kernel implements absolute addressing
     * The child of a node is read through the child-pointer array, at the entry counted from the children before it
     */
    @Test
    @DisplayName("DAG kernel reads a child through the child-pointer array")
    void testDAGKernelAbsoluteAddressing() {
        assertDoesNotThrow(() -> {
            renderer = new DAGOpenCLRenderer(512, 512);
            var code = kernelCode();
            assertContains(code, "uint start = pageBases[page] + getChildPtr(node.childDescriptor);");
            assertContains(code, "uint entry = stack[top].childPtr + popcount(stack[top].childMask & ((1u << best) - 1u));");
            assertContains(code, "nodeIdx = childPointers[entry];");
        });
    }

    /**
     * TDD Test 4: Kernel validates DAG data structures match Java representation
     * Ensures GPU node format matches ESVONodeUnified (8 bytes)
     */
    @Test
    @DisplayName("DAG node structure matches Java representation")
    void testBitPackingConsistency_DAGvsJava() {
        // Java node structure
        var javaNode = new ESVONodeUnified();
        javaNode.setValid(true);
        javaNode.setChildMask(0xFF);
        javaNode.setChildPtr(42);
        renderer = new DAGOpenCLRenderer(512, 512);
        var code = kernelCode();

        // the fields the kernel extracts are where the Java node puts them
        var descriptor = javaNode.getChildDescriptor();
        assertContains(code, "return (descriptor >> 8) & 0xFF;");
        assertEquals(0xFF, (descriptor >> 8) & 0xFF, "child mask");
        assertContains(code, "return (descriptor >> 17) & 0x3FFF;");
        assertEquals(42, (descriptor >> 17) & 0x3FFF, "child pointer");
    }

    /**
     * TDD Test 5: Stack-based traversal validated
     * Ensures kernel uses bounded stack for depth-first traversal
     */
    @Test
    @DisplayName("DAG kernel uses stack-based traversal")
    void testStackBasedTraversalWithDAG() {
        assertDoesNotThrow(() -> {
            renderer = new DAGOpenCLRenderer(512, 512);
            var code = kernelCode();
            assertContains(code, "#define MAX_TRAVERSAL_DEPTH 24");
            assertContains(code, "Frame stack[MAX_TRAVERSAL_DEPTH];");
            assertContains(code, "if (stackPtr >= MAX_TRAVERSAL_DEPTH) {");
        });
    }

    /**
     * TDD Test 6: Leaf node identification works with DAG semantics
     * DAG nodes are identified as leaves by childMask == 0
     */
    @Test
    @DisplayName("DAG kernel correctly identifies leaf nodes (childMask == 0)")
    void testLeafNodeIdentification_WithDAG() {
        assertDoesNotThrow(() -> {
            testDAG = createTestDAG();
            renderer = new DAGOpenCLRenderer(512, 512);

            // Validate leaf detection logic
            // Leaf nodes should have childMask == 0
            var leafNode = testDAG.getNode(1);  // Should be leaf from our test DAG
            assertEquals(0, leafNode.getChildMask(), "Test DAG leaf should have childMask == 0");
            assertContains(kernelCode(), "if (childMask == 0) {");
        });
    }

    /**
     * TDD Test 7: Absolute addressing mode validation
     * DAG requires absolute addressing, not relative
     */
    @Test
    @DisplayName("DAGOpenCLRenderer validates absolute addressing mode")
    void testAddressingModeValidation() {
        testDAG = createTestDAG();
        renderer = new DAGOpenCLRenderer(512, 512);

        // Should validate DAG has absolute addressing
        assertEquals(PointerAddressingMode.ABSOLUTE, testDAG.getAddressingMode(),
                "Test DAG should use absolute addressing");

        // Verify renderer knows about absolute addressing mode
        assertDoesNotThrow(() -> {
            // Just verify the getter doesn't throw (actual upload needs GPU init)
            assertContains(kernelCode(), "nodeIdx = childPointers[entry];");
        });
    }

    /**
     * TDD Test 8: Kernel compilation with absolute addressing
     * A child index is never relative to the parent node
     */
    @Test
    @DisplayName("Kernel compiles with absolute addressing child resolution")
    void testAbsoluteAddressChildResolution() {
        assertDoesNotThrow(() -> {
            renderer = new DAGOpenCLRenderer(512, 512);
            var code = kernelCode();

            // the array holds node indices: the child is that entry, not an offset from its parent
            assertContains(code, "nodeIdx = childPointers[entry];");
            assertFalse(code.contains("nodeIdx +="), "no child index is relative to the parent's");
            assertFalse(code.contains("nodeIdx + "), "no child index is relative to the parent's");
        });
    }

    // ==================== Stream A: Shared Memory Cache Tests ====================

    /**
     * Stream A Test 1: Cache Entry structure exists
     * Validates kernel defines CacheEntry with required fields
     */
    @Test
    @DisplayName("Stream A: Kernel defines CacheEntry structure")
    void testCacheEntryStructureExists() {
        assertDoesNotThrow(() -> {
            renderer = new DAGOpenCLRenderer(512, 512);
            var code = kernelCode();
            assertTrue(code.matches("(?s).*typedef struct \\{\\s*DAGNode node;\\s*uint globalIdx;\\s*uint valid;\\s*\\} CacheEntry;.*"),
                       "CacheEntry should be node, globalIdx and valid");
        });
    }

    /**
     * Stream A Test 2: Shared memory cache allocation
     * Validates kernel allocates __local memory for node cache
     */
    @Test
    @DisplayName("Stream A: Kernel allocates shared memory cache")
    void testSharedMemoryCacheAllocation() {
        assertDoesNotThrow(() -> {
            renderer = new DAGOpenCLRenderer(512, 512);
            var code = kernelCode();
            assertContains(code, "#define CACHE_SIZE 1024");
            assertContains(code, "__local CacheEntry nodeCache[CACHE_SIZE];");
        });
    }

    /**
     * Stream A Test 3: Cache lookup function exists
     * Validates kernel implements loadNodeCached() function
     */
    @Test
    @DisplayName("Stream A: Kernel implements cache lookup function")
    void testCacheLookupFunctionExists() {
        assertDoesNotThrow(() -> {
            renderer = new DAGOpenCLRenderer(512, 512);
            var code = kernelCode();
            assertContains(code, "DAGNode loadNodeCached(");
            assertContains(code, "uint slot = hashNodeIdx(nodeIdx);");
            // a slot answers only for the node it holds
            assertContains(code, "if (nodeCache[slot].valid == 1 && nodeCache[slot].globalIdx == nodeIdx) {");
        });
    }

    /**
     * Stream A Test 4: Traversal uses cached access
     * Validates traverseDAG() uses loadNodeCached() instead of direct access
     */
    @Test
    @DisplayName("Stream A: Traversal function uses cached node access")
    void testTraversalUsesCachedAccess() {
        assertDoesNotThrow(() -> {
            renderer = new DAGOpenCLRenderer(512, 512);
            var code = kernelCode();
            var start = code.indexOf("IntersectionResult traverseDAG(");
            var end = code.indexOf("__kernel void rayTraverseDAG(");
            assertTrue(start >= 0 && end > start, "traverseDAG should precede the kernels");

            var traversal = code.substring(start, end);
            assertContains(traversal, "? loadNodeCached(nodePool, nodeCache, nodeIdx)");
        });
    }
}
