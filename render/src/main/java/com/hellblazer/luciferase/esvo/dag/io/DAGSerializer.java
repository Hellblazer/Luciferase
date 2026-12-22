package com.hellblazer.luciferase.esvo.dag.io;

import com.hellblazer.luciferase.esvo.dag.DAGLimits;
import com.hellblazer.luciferase.esvo.dag.DAGOctreeData;
import com.hellblazer.luciferase.esvo.dag.DAGOctreeDataImpl;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Serializer for DAG octree data to .dag file format.
 *
 * <p>File format, version 2 (Luciferase-r8jrw):
 * <ul>
 *   <li>32-byte header (magic, version, the page shift, metadata)</li>
 *   <li>Node pool (8 bytes per node)</li>
 *   <li>Child-pointer table: its entry count (4 bytes), then the entries (4 bytes each). The children of a node are
 *       read from it, so a DAG read without it takes the pointer of a node for the index of its first child. Version 1
 *       did not hold it.</li>
 *   <li>Page base table: its entry count (4 bytes), then the entries (4 bytes each): for each page of
 *       {@code 1 << pageShift} nodes (the page shift is the byte after the strategy in the header, 11), the entry of the
 *       child-pointer table where the run of its first node begins; the 14-bit child pointer of a node is an offset from
 *       it, so the table can be any size up to the range of an int</li>
 *   <li>JSON metadata section (length-prefixed)</li>
 * </ul>
 *
 * <p>All multi-byte integers use little-endian byte order for cross-platform compatibility. The writer refuses a DAG whose
 * tables and nodes do not make one (a child that is no node, a page base the child-pointer table lacks, a far flag, a cycle),
 * and one the reader would refuse for its size ({@link DAGLimits}: 100,000,000 nodes, 1 GiB in all), before it writes anything.
 */
public class DAGSerializer {
    private static final int MAGIC_NUMBER = 0x44414721; // "DAG!"
    static final byte VERSION = 2;

    /**
     * Serialize a DAG octree to a .dag file.
     *
     * @param dag the DAG octree data to serialize
     * @param file the output file path
     * @throws IOException if I/O error occurs
     * @throws IllegalArgumentException if the nodes and tables of the DAG do not make a DAG
     */
    public static void serialize(DAGOctreeData dag, Path file) throws IOException {
        var childPointers = dag.getChildPointers();
        var pageBases = dag.getPageBases();
        var metadata = dag.getMetadata();
        var jsonBytes = """
            {
              "uniqueNodeCount": %d,
              "originalNodeCount": %d,
              "compressionRatio": %.2f,
              "memorySavedBytes": %d,
              "buildTime": "%s"
            }
            """.formatted(
                metadata.uniqueNodeCount(),
                metadata.originalNodeCount(),
                metadata.compressionRatio(),
                metadata.memorySavedBytes(),
                metadata.buildTime()
            ).getBytes(StandardCharsets.UTF_8);

        // The ceilings of the reader first, from the counts alone (in long): a file it would refuse is not written
        var tooBig = DAGLimits.fileProblem(dag.nodeCount(), childPointers.length, pageBases.length, jsonBytes.length);
        if (tooBig != null) {
            throw new IllegalArgumentException("the DAG cannot be written: " + tooBig);
        }
        var problem = DAGOctreeDataImpl.problem(dag.nodes(), childPointers, pageBases);
        if (problem != null) {
            throw new IllegalArgumentException("the DAG cannot be written: " + problem);
        }
        try (var channel = FileChannel.open(
            file,
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.TRUNCATE_EXISTING)) {

            // Write 32-byte header
            var header = ByteBuffer.allocate(DAGLimits.HEADER_BYTES)
                .order(ByteOrder.LITTLE_ENDIAN);
            header.putInt(MAGIC_NUMBER);
            header.put(VERSION);
            header.put((byte) dag.getMetadata().hashAlgorithm().ordinal());
            header.put((byte) dag.getMetadata().strategy().ordinal());
            header.put((byte) DAGOctreeData.PAGE_SHIFT);
            header.putInt(dag.nodeCount());
            header.putInt(dag.getMetadata().originalNodeCount());
            header.putShort((short) dag.maxDepth());
            header.putShort((short) dag.getMetadata().sharedSubtreeCount());
            header.putInt((int) dag.getMetadata().buildTime().toMillis());
            header.putLong(dag.getMetadata().sourceHash());
            header.flip();
            writeAll(channel, header);

            // Write node pool: at most 100,000,000 nodes, so under 1 GiB
            var nodes = ByteBuffer.allocate(DAGLimits.nodeBufferBytes(dag.nodeCount())).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < dag.nodeCount(); i++) {
                var node = dag.getNode(i);
                nodes.putInt(node.getChildDescriptor());
                nodes.putInt(node.getContourDescriptor());
            }
            nodes.flip();
            writeAll(channel, nodes);

            // Write the child-pointer table and the page base table, each with its count
            writeTable(channel, childPointers);
            writeTable(channel, pageBases);

            // Write metadata JSON
            var jsonLengthBuffer = ByteBuffer.allocate(4)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putInt(jsonBytes.length);
            jsonLengthBuffer.flip();
            writeAll(channel, jsonLengthBuffer);
            writeAll(channel, ByteBuffer.wrap(jsonBytes));
        }
    }

    private static void writeTable(FileChannel channel, int[] table) throws IOException {
        var buffer = ByteBuffer.allocate(4 + DAGLimits.tableBufferBytes(table.length)).order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(table.length);
        for (int entry : table) {
            buffer.putInt(entry);
        }
        buffer.flip();
        writeAll(channel, buffer);
    }

    private static void writeAll(FileChannel channel, ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) {
            channel.write(buffer);
        }
    }
}
