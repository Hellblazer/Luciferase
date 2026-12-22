package com.hellblazer.luciferase.esvo.dag.io;

import com.hellblazer.luciferase.esvo.core.ESVONodeUnified;
import com.hellblazer.luciferase.esvo.dag.CompressionStrategy;
import com.hellblazer.luciferase.esvo.dag.DAGMetadata;
import com.hellblazer.luciferase.esvo.dag.DAGLimits;
import com.hellblazer.luciferase.esvo.dag.DAGOctreeData;
import com.hellblazer.luciferase.esvo.dag.DAGOctreeDataImpl;
import com.hellblazer.luciferase.esvo.dag.HashAlgorithm;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.Map;

/**
 * Deserializer for DAG octree data from .dag file format.
 *
 * <p>Validates file format and reconstructs DAG octree data structures. Reads version 2 of the .dag format (the
 * child-pointer table and the page base table follow the node pool; see {@link DAGSerializer}). Version 1 files held no
 * child-pointer table, so the children of their nodes are not recoverable and they are refused. The nodes and tables are
 * checked as a DAG before it is returned: a child that is no node, a page base the child-pointer table lacks, a far flag, or a cycle is a
 * {@link DAGFormatException}.
 */
public class DAGDeserializer {
    private static final int MAGIC_NUMBER = 0x44414721;
    private static final int HEADER_SIZE = DAGLimits.HEADER_BYTES;

    /**
     * Deserialize a DAG octree from a .dag file.
     *
     * @param file the input file path
     * @return the reconstructed DAG octree data
     * @throws IOException if I/O error occurs
     * @throws DAGFormatException if file format validation fails
     */
    public static DAGOctreeData deserialize(Path file) throws IOException {
        ByteBuffer in;
        try (var channel = FileChannel.open(file, StandardOpenOption.READ)) {
            long size = channel.size();
            var tooLarge = DAGLimits.fileSizeProblem(size);
            if (tooLarge != null) {
                throw new DAGFormatException(tooLarge);
            }
            in = ByteBuffer.allocate((int) size).order(ByteOrder.LITTLE_ENDIAN);
            while (in.hasRemaining() && channel.read(in) > 0) {
                // read to the end
            }
            if (in.hasRemaining()) {
                throw new DAGFormatException("File shorter than its size: " + in.remaining() + " bytes not read");
            }
            in.flip();
        } catch (IOException e) {
            throw new DAGFormatException("Failed to deserialize DAG file: " + e.getMessage(), e);
        }

        if (in.remaining() < HEADER_SIZE) {
            throw new DAGFormatException("File too small for header (got " + in.remaining() + " bytes, expected " + HEADER_SIZE + ")");
        }
        int magic = in.getInt();
        if (magic != MAGIC_NUMBER) {
            throw new DAGFormatException("Invalid magic number: 0x" + Integer.toHexString(magic));
        }

        byte version = in.get();
        if (version == 1) {
            throw new DAGFormatException("DAG format version 1 holds no child-pointer table, so the children of its nodes cannot be "
                                         + "found; rebuild and write the DAG again (this reader reads version " + DAGSerializer.VERSION + ")");
        }
        if (version != DAGSerializer.VERSION) {
            throw new DAGFormatException("Unsupported DAG format version: " + version);
        }

        byte hashAlgoOrd = in.get();
        byte strategyOrd = in.get();
        int pageShift = in.get();
        if (pageShift != DAGOctreeData.PAGE_SHIFT) {
            throw new DAGFormatException("The file's page shift is " + pageShift + " and this reader reads " + DAGOctreeData.PAGE_SHIFT
                                         + (pageShift == 0 ? ": a version 2 file written before the page base table (that byte was reserved, 0); " : "; ")
                                         + "rebuild the DAG and write it again");
        }

        int nodeCount = in.getInt();
        int originalNodeCount = in.getInt();
        short maxDepth = in.getShort();
        short sharedSubtreeCount = in.getShort();
        int buildTimeMs = in.getInt();
        long sourceHash = in.getLong();

        if (nodeCount <= 0) {
            throw new DAGFormatException("Invalid node count: " + nodeCount);
        }
        if (nodeCount > DAGLimits.MAX_NODES) {
            throw new DAGFormatException("Node count too large (possible corruption): " + nodeCount + "; this reader reads at most " + DAGLimits.MAX_NODES);
        }
        if (hashAlgoOrd < 0 || hashAlgoOrd >= HashAlgorithm.values().length) {
            throw new DAGFormatException("Invalid hash algorithm: " + hashAlgoOrd);
        }
        if (strategyOrd < 0 || strategyOrd >= CompressionStrategy.values().length) {
            throw new DAGFormatException("Invalid compression strategy: " + strategyOrd);
        }

        // Read nodes
        if ((long) nodeCount * 8 > in.remaining()) {
            throw new DAGFormatException("Incomplete node data: " + nodeCount + " nodes need " + (long) nodeCount * 8 + " bytes and "
                                         + in.remaining() + " remain");
        }
        var nodes = new ESVONodeUnified[nodeCount];
        for (int i = 0; i < nodeCount; i++) {
            int childDescriptor = in.getInt();
            int contourDescriptor = in.getInt();
            nodes[i] = new ESVONodeUnified(childDescriptor, contourDescriptor);
        }

        var childPointers = readTable(in, "child-pointer", Integer.MAX_VALUE);
        var pageBases = readTable(in, "page base", DAGOctreeData.pageCount(nodeCount));
        if (pageBases.length != DAGOctreeData.pageCount(nodeCount)) {
            // checked here, not left to the nodes-and-tables check: a short table makes the bytes after it read as the metadata
            throw new DAGFormatException("The page base table has " + pageBases.length + " entries and " + nodeCount + " nodes need "
                                         + DAGOctreeData.pageCount(nodeCount));
        }

        // Read metadata JSON (length prefix)
        if (in.remaining() < 4) {
            throw new DAGFormatException("Missing JSON metadata length");
        }
        int jsonLength = in.getInt();
        if (jsonLength < 0 || jsonLength > DAGLimits.MAX_JSON_BYTES) {
            throw new DAGFormatException("Invalid JSON length: " + jsonLength);
        }
        if (in.remaining() < jsonLength) {
            throw new DAGFormatException("Incomplete JSON metadata");
        }

        in.position(in.position() + jsonLength);
        if (in.hasRemaining()) {
            throw new DAGFormatException(in.remaining() + " bytes follow the metadata: the file is longer than its tables and metadata");
        }

        var problem = DAGOctreeDataImpl.problem(nodes, childPointers, pageBases);
        if (problem != null) {
            throw new DAGFormatException("The file does not hold a DAG: " + problem);
        }

        // Reconstruct metadata from header values
        var metadata = new DAGMetadata(
            nodeCount,
            originalNodeCount,
            maxDepth,
            sharedSubtreeCount,
            Map.of(),  // sharingByDepth - empty for deserialized DAGs
            Duration.ofMillis(buildTimeMs),
            HashAlgorithm.values()[hashAlgoOrd],
            CompressionStrategy.values()[strategyOrd],
            sourceHash
        );

        return new DAGOctreeDataImpl(nodes, childPointers, pageBases, metadata);
    }

    /** A table of ints with its count in front, the count checked against the bytes that remain and {@code cap}. */
    private static int[] readTable(ByteBuffer in, String name, int cap) {
        if (in.remaining() < 4) {
            throw new DAGFormatException("Missing " + name + " table count");
        }
        int count = in.getInt();
        if (count < 0 || count > cap) {
            throw new DAGFormatException("Invalid " + name + " table count: " + count);
        }
        if ((long) count * 4 > in.remaining()) {
            throw new DAGFormatException("Incomplete " + name + " table: " + count + " entries need " + (long) count * 4 + " bytes and "
                                         + in.remaining() + " remain");
        }
        var table = new int[count];
        for (int i = 0; i < count; i++) {
            table[i] = in.getInt();
        }
        return table;
    }
}
