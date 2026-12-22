package com.hellblazer.luciferase.esvo.dag;

/**
 * The size ceilings of a DAG, in one place (Luciferase-r8jrw). There are four, and each is a different thing:
 *
 * <ul>
 *   <li><b>In memory</b>: the node array and the child-pointer array are Java arrays, so a DAG holds at most
 *       {@link #MAX_BUILD_TABLE_ENTRIES} child-pointer entries ({@code Integer.MAX_VALUE - 16}); the builder refuses a source
 *       tree that needs more. The node count is bounded by the source tree.</li>
 *   <li><b>In a buffer</b> ({@link DAGOctreeData#nodesToByteBuffer()}, the upload to the GPU): a {@code ByteBuffer} holds
 *       {@link #MAX_BUFFER_BYTES} bytes, which is {@link #maxNodesInBuffer()} nodes of 8 bytes (268,435,455) or
 *       {@link #maxEntriesInBuffer()} table entries of 4 bytes (536,870,911). Past that the buffer is refused with a message.</li>
 *   <li><b>In a file</b>: at most {@link #MAX_NODES} nodes (100,000,000) and {@link #MAX_FILE_BYTES} bytes (1 GiB) in all, node
 *       pool and tables and metadata together, because the reader reads the file whole into memory. The writer refuses, before it
 *       writes anything, a DAG the reader would refuse.</li>
 * </ul>
 *
 * <p>All the size arithmetic is in {@code long}.
 */
public final class DAGLimits {

    /** The most nodes the file format holds. */
    public static final long MAX_NODES = 100_000_000L;

    /** The most bytes a .dag file holds: the reader reads it whole into memory. */
    public static final long MAX_FILE_BYTES = 1L << 30;

    /** The most bytes of the JSON metadata section the reader accepts. */
    public static final long MAX_JSON_BYTES = 1_000_000L;

    /** The size of the file header. */
    public static final int HEADER_BYTES = 32;

    /** The most bytes a {@link java.nio.ByteBuffer} holds. */
    public static final long MAX_BUFFER_BYTES = Integer.MAX_VALUE;

    /** The most child-pointer entries the builder makes: the array limit. */
    public static final long MAX_BUILD_TABLE_ENTRIES = Integer.MAX_VALUE - 16L;

    private static final int NODE_BYTES = 8;
    private static final int ENTRY_BYTES = 4;

    private DAGLimits() {
    }

    /** The most nodes a buffer of 8 bytes each holds. */
    public static long maxNodesInBuffer() {
        return MAX_BUFFER_BYTES / NODE_BYTES;
    }

    /** The most table entries a buffer of 4 bytes each holds. */
    public static long maxEntriesInBuffer() {
        return MAX_BUFFER_BYTES / ENTRY_BYTES;
    }

    /**
     * The size of the file of a DAG: the header, the node pool, the child-pointer table and the page base table (each with its
     * 4-byte count) and the metadata section (with its 4-byte length).
     */
    public static long fileBytes(long nodes, long childEntries, long pageEntries, long jsonBytes) {
        return HEADER_BYTES + nodes * NODE_BYTES + 4 + childEntries * ENTRY_BYTES + 4 + pageEntries * ENTRY_BYTES + 4 + jsonBytes;
    }

    /**
     * Why the writer cannot write, and the reader cannot read, a DAG of these counts, or {@code null} when it can.
     * The message names the count and the ceiling.
     */
    public static String fileProblem(long nodes, long childEntries, long pageEntries, long jsonBytes) {
        if (nodes <= 0) {
            return "the DAG has " + nodes + " nodes and a file holds at least 1";
        }
        if (nodes > MAX_NODES) {
            return "the DAG has " + nodes + " nodes and a file holds at most " + MAX_NODES;
        }
        long bytes = fileBytes(nodes, childEntries, pageEntries, jsonBytes);
        if (bytes > MAX_FILE_BYTES) {
            return "the file would be " + bytes + " bytes (" + nodes + " nodes, " + childEntries + " child-pointer entries, " + pageEntries
                   + " page bases) and a file holds at most " + MAX_FILE_BYTES;
        }
        return null;
    }

    /** Why a file of {@code size} bytes is not read, or {@code null}. */
    public static String fileSizeProblem(long size) {
        return size > MAX_FILE_BYTES
               ? "File too large: " + size + " bytes; this reader reads at most " + MAX_FILE_BYTES + " bytes"
               : null;
    }

    /**
     * The byte size of a buffer of {@code nodes} nodes.
     *
     * @throws IllegalStateException when the buffer would pass {@link #MAX_BUFFER_BYTES}, which an int multiplication would not notice
     */
    public static int nodeBufferBytes(long nodes) {
        if (nodes < 0 || nodes > maxNodesInBuffer()) {
            throw new IllegalStateException("a buffer of " + nodes + " nodes of " + NODE_BYTES + " bytes passes the " + MAX_BUFFER_BYTES
                                            + " bytes a buffer holds (at most " + maxNodesInBuffer() + " nodes)");
        }
        return (int) (nodes * NODE_BYTES);
    }

    /**
     * The byte size of a buffer of {@code entries} table entries.
     *
     * @throws IllegalStateException when the buffer would pass {@link #MAX_BUFFER_BYTES}
     */
    public static int tableBufferBytes(long entries) {
        if (entries < 0 || entries > maxEntriesInBuffer()) {
            throw new IllegalStateException("a buffer of " + entries + " table entries of " + ENTRY_BYTES + " bytes passes the "
                                            + MAX_BUFFER_BYTES + " bytes a buffer holds (at most " + maxEntriesInBuffer() + " entries)");
        }
        return (int) (entries * ENTRY_BYTES);
    }
}
