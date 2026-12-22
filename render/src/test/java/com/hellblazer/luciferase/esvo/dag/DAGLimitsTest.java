package com.hellblazer.luciferase.esvo.dag;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The size computations as pure functions, at their boundaries, with no memory allocated (Luciferase-r8jrw). The values the
 * old code overflowed at: 2^28 nodes of 8 bytes and 2^29 entries of 4 bytes are 2^31 bytes, which an int multiplication
 * turns negative.
 */
class DAGLimitsTest {

    @Test
    void theBufferSizesStopAtTheLastCountAnIntHolds() {
        assertEquals(268_435_455L, DAGLimits.maxNodesInBuffer());
        assertEquals(536_870_911L, DAGLimits.maxEntriesInBuffer());
        assertEquals(Integer.MAX_VALUE - 7, DAGLimits.nodeBufferBytes((1L << 28) - 1));
        assertEquals(Integer.MAX_VALUE - 3, DAGLimits.tableBufferBytes((1L << 29) - 1));
        assertEquals(0, DAGLimits.nodeBufferBytes(0));
        assertEquals(0, DAGLimits.tableBufferBytes(0));
    }

    @Test
    void aBufferOneCountPastTheLimitIsRefusedWithAMessageNotOverflowed() {
        var nodes = assertThrows(IllegalStateException.class, () -> DAGLimits.nodeBufferBytes(1L << 28));
        assertTrue(nodes.getMessage().contains("268435456") && nodes.getMessage().contains("268435455"), nodes.getMessage());
        var table = assertThrows(IllegalStateException.class, () -> DAGLimits.tableBufferBytes(1L << 29));
        assertTrue(table.getMessage().contains("536870912") && table.getMessage().contains("536870911"), table.getMessage());
        assertThrows(IllegalStateException.class, () -> DAGLimits.nodeBufferBytes(Long.MAX_VALUE));
        assertThrows(IllegalStateException.class, () -> DAGLimits.tableBufferBytes(-1));
    }

    @Test
    void theFileCeilingsAreTheReadersAndAreOneAtTheBoundary() {
        assertEquals(100_000_000L, DAGLimits.MAX_NODES);
        assertEquals(1L << 30, DAGLimits.MAX_FILE_BYTES);
        assertNull(DAGLimits.fileProblem(100_000_000L, 0, 1, 200), "the most nodes, with no table, fit in 1 GiB");
        var nodes = DAGLimits.fileProblem(100_000_001L, 0, 1, 200);
        assertTrue(nodes.contains("100000001") && nodes.contains("100000000"), nodes);
        assertNotNull(DAGLimits.fileProblem(0, 0, 0, 0));
        assertNotNull(DAGLimits.fileProblem(-3, 0, 0, 0));
    }

    @Test
    void theFileSizeIsDecidedInLongAndRefusedExactlyPastOneGiB() {
        // a file of exactly 1 GiB: 1 node, the rest in the child table
        long entries = (DAGLimits.MAX_FILE_BYTES - DAGLimits.fileBytes(1, 0, 1, 200)) / 4;
        long bytes = DAGLimits.fileBytes(1, entries, 1, 200);
        assertTrue(bytes <= DAGLimits.MAX_FILE_BYTES && bytes + 4 > DAGLimits.MAX_FILE_BYTES, "the largest table that fits: " + bytes);
        assertNull(DAGLimits.fileProblem(1, entries, 1, 200));
        var past = DAGLimits.fileProblem(1, entries + 1, 1, 200);
        assertTrue(past.contains(Long.toString(DAGLimits.fileBytes(1, entries + 1, 1, 200))) && past.contains("1073741824"), past);

        // counts that overflow an int when multiplied, and a long that is not reached by one
        assertNotNull(DAGLimits.fileProblem(1, 1L << 29, 1, 200), "2^29 entries are 2^31 bytes");
        assertTrue(DAGLimits.fileBytes(1L << 28, 0, 0, 0) > Integer.MAX_VALUE, "2^28 nodes are 2^31 bytes, in long");
        assertTrue(DAGLimits.fileProblem(1L << 28, 0, 1, 0).contains("100000000"));
        assertNotNull(DAGLimits.fileProblem(100_000_000L, 70_000_000L, 48_829, 200), "100M nodes and 70M entries are 1.08 GB");
    }

    @Test
    void theReaderSizeCheckIsAPureFunctionOfTheSize() {
        assertNull(DAGLimits.fileSizeProblem(0));
        assertNull(DAGLimits.fileSizeProblem(1L << 30));
        var problem = DAGLimits.fileSizeProblem((1L << 30) + 1);
        assertEquals("File too large: 1073741825 bytes; this reader reads at most 1073741824 bytes", problem);
    }
}
