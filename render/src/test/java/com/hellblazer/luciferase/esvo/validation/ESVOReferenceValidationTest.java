package com.hellblazer.luciferase.esvo.validation;

import com.hellblazer.luciferase.esvo.core.ESVONodeUnified;
import com.hellblazer.luciferase.esvo.core.ESVORay;
import com.hellblazer.luciferase.esvo.core.ESVOStack;
import com.hellblazer.luciferase.esvo.core.ESVOTraversal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.DisplayName;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks the CPU node layout, child indexing, ray mirroring and traversal stack against the CUDA reference of Laine and
 * Karras (2010): an 8-byte node, popcount-sparse child indexing, a [0,1] octree and a 23-level stack.
 */
public class ESVOReferenceValidationTest {
    // Reference implementation constant
    private static final int CAST_STACK_DEPTH = 23;

    @Test
    @DisplayName("Validate node structure matches reference")
    void testNodeStructure() {
        // childPtr=1 (bits 17-30), far=0, childMask=0xF5 (bits 8-15), leafMask=0x55 (bits 0-7)
        var node = new ESVONodeUnified(0x0002F555, 0);

        assertEquals(0xF5, node.getChildMask(), "Child mask extraction");
        assertEquals(0x55, node.getLeafMask(), "Leaf mask extraction");
        assertEquals(1, node.getChildPtr(), "Child pointer extraction");
        assertFalse(node.isFar(), "Far bit check");
        assertTrue(node.hasChild(0), "Child 0 should exist");
        assertFalse(node.hasChild(1), "Child 1 should not exist");
        assertTrue(node.hasChild(2), "Child 2 should exist");
    }

    @Test
    @DisplayName("Validate child indexing algorithm")
    void testChildIndexing() {
        // Children at 0, 2, 4, 5, 6, 7; childPtr 0, so they sit at the parent index plus their rank
        var node = new ESVONodeUnified();
        node.setChildMask(0b11110101);
        int[] slots = { 0, 2, 4, 5, 6, 7 };
        for (int rank = 0; rank < slots.length; rank++) {
            assertEquals(100 + rank, node.getChildIndex(slots[rank], 100), "slot " + slots[rank]);
        }
        assertThrows(IllegalArgumentException.class, () -> node.getChildIndex(1, 100));
        assertThrows(IllegalArgumentException.class, () -> node.getChildIndex(3, 100));
    }

    @Test
    @DisplayName("Validate coordinate system transformation")
    void testCoordinateSystem() {
        // A root whose eight children are all leaves, in [0,1]: slot bit 0 is x, bit 1 y, bit 2 z
        var nodes = new ESVONodeUnified[9];
        nodes[0] = new ESVONodeUnified();
        nodes[0].setChildMask(0xFF);
        nodes[0].setLeafMask(0xFF);
        nodes[0].setChildPtr(1);
        for (int i = 1; i < nodes.length; i++) {
            nodes[i] = new ESVONodeUnified();
        }

        // Down the z axis the ray meets the upper-z child, up the z axis the lower one, both at t = 0.5
        var down = ESVOTraversal.castRay(new ESVORay(0.25f, 0.75f, 2.0f, 0f, 0f, -2f), nodes, null, 0);
        assertTrue(down.hit);
        assertEquals(6, down.childIndex, "x low, y high, z high");
        assertEquals(0.5f, down.t, 1e-5f);
        var up = ESVOTraversal.castRay(new ESVORay(0.75f, 0.25f, -1.0f, 0f, 0f, 2f), nodes, null, 0);
        assertTrue(up.hit);
        assertEquals(1, up.childIndex, "x high, y low, z low");
        assertEquals(0.5f, up.t, 1e-5f);
    }

    @Test
    @DisplayName("Validate stack management")
    void testStackManagement() {
        assertEquals(CAST_STACK_DEPTH, ESVORay.CAST_STACK_DEPTH);
        var stack = new ESVOStack();
        assertEquals(0, stack.getDepth());

        stack.write(5, 42, 0.75f);

        assertEquals(42, stack.readNode(5), "Stack node retrieval");
        assertEquals(0.75f, stack.readTmax(5), 0f, "Stack tmax retrieval");
        assertEquals(6, stack.getDepth());
        assertFalse(stack.hasEntry(4));
    }

    @Test
    @DisplayName("✅ ARCHITECTURAL VALIDATION: Child indexing algorithm unified")
    void testCriticalBugChildIndexing() {
        // Node 0 of a far-pointer tree: children 4-7, the offset to the first held in the far table
        var node = new ESVONodeUnified();
        node.setChildMask(0xF0);
        node.setFar(true);
        node.setChildPtr(0);
        var nodes = new ESVONodeUnified[7];
        nodes[0] = node;
        for (int i = 1; i < nodes.length; i++) {
            nodes[i] = new ESVONodeUnified();
        }
        int[] farPointers = { 3 };
        var tree = new ESVOTraversal.Tree(nodes, farPointers);

        for (int slot = 4; slot < 8; slot++) {
            int expected = 3 + (slot - 4);
            assertEquals(expected, node.getChildIndex(slot, 0, farPointers), "node, slot " + slot);
            assertEquals(expected, tree.childOf(0, slot), "traversal tree, slot " + slot);
        }
        assertEquals(-1, tree.childOf(0, 3), "no child in slot 3");
    }

    @Test
    @DisplayName("✅ ARCHITECTURAL VALIDATION: Node structures unified")
    void testCriticalBugNodeStructure() {
        assertEquals(8, ESVONodeUnified.SIZE_BYTES, "int2, as in the reference");
        var node = new ESVONodeUnified(0x0002F555, 0x0000ABCD);
        var buffer = java.nio.ByteBuffer.allocate(ESVONodeUnified.SIZE_BYTES);

        node.writeTo(buffer);

        assertEquals(8, buffer.position());
        buffer.flip();
        assertEquals(0x0002F555, buffer.getInt(), "child descriptor first");
        assertEquals(0x0000ABCD, buffer.getInt(), "contour descriptor second");
        buffer.flip();
        var read = ESVONodeUnified.fromByteBuffer(buffer);
        assertEquals(0x0002F555, read.getChildDescriptor());
        assertEquals(0x0000ABCD, read.getContourDescriptor());
        assertEquals(0xCD, read.getContourMask());
        assertEquals(0xAB, read.getContourPtr());
    }
}
