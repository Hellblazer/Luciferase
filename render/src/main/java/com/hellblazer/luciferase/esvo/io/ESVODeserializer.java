package com.hellblazer.luciferase.esvo.io;

import com.hellblazer.luciferase.esvo.core.ESVOOctreeData;
import com.hellblazer.luciferase.esvo.core.ESVONodeUnified;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Deserializer for ESVO octree data.
 *
 * <p>Reads VERSION_4 (sparse pairs + farPointers, the node layout recorded in the header). Files of versions 1 to 3 are
 * refused, whatever they hold: they record no layout, those written before 2026-12-20 number the children of a node in
 * hash-map order (which cannot be undone), and a version-3 file written since holds the unified layout but cannot be told
 * from the others. The message says to rebuild from the source.
 *
 * <p>Security guards applied before any allocation:
 * <ul>
 *   <li>nodeCount validated: non-negative, {@code nodeCount * 12L <= channel.size()},
 *       and {@code <= MAX_SAFE_NODE_COUNT}</li>
 *   <li>farPtrCount validated similarly</li>
 *   <li>metadataSize and metadataOffset validated: the section lies within the file</li>
 *   <li>node/far-pointer reads use a fill loop; premature EOF throws {@link EOFException}</li>
 * </ul>
 */
public class ESVODeserializer {

    /** Result containing both octree and optional metadata. */
    public static class Result {
        public final ESVOOctreeData octree;
        public final ESVOMetadata metadata;

        public Result(ESVOOctreeData octree, ESVOMetadata metadata) {
            this.octree = octree;
            this.metadata = metadata;
        }
    }

    /** Deserialize octree data from file. */
    public ESVOOctreeData deserialize(Path inputFile) throws IOException {
        try (FileChannel channel = FileChannel.open(inputFile, StandardOpenOption.READ)) {
            ESVOFileFormat.Header header = readHeader(channel);
            ESVOOctreeData octree = new ESVOOctreeData(Math.max(header.nodeCount * 8 + 1024, 100000));
            readNodes(channel, octree, header);
            // The file holds no depth or counts; they are read from the tree (Luciferase-r8jrw)
            octree.updateStatistics();
            return octree;
        }
    }

    /** Deserialize with optional metadata. */
    public Result deserializeWithMetadata(Path inputFile) throws IOException {
        try (FileChannel channel = FileChannel.open(inputFile, StandardOpenOption.READ)) {
            ESVOFileFormat.Header header = readHeader(channel);
            ESVOOctreeData octree = new ESVOOctreeData(Math.max(header.nodeCount * 8 + 1024, 100000));
            readNodes(channel, octree, header);
            octree.updateStatistics();

            ESVOMetadata metadata = null;
            if (header.metadataOffset != 0 || header.metadataSize != 0) {   // 0 and 0 is absent; anything else must lie in the file
                metadata = readMetadata(channel, header);
            }
            return new Result(octree, metadata);
        }
    }

    // -------------------------------------------------------------------------
    // Private helpers
    // -------------------------------------------------------------------------

    private ESVOFileFormat.Header readHeader(FileChannel channel) throws IOException {
        long fileSize = channel.size();
        ESVOFileFormat.Header header = new ESVOFileFormat.Header();

        // magic and version first: a file of an old version has a shorter header and is refused before it is read further
        ByteBuffer first = ByteBuffer.allocate(8);
        first.order(ByteOrder.LITTLE_ENDIAN);
        fillBuffer(channel, first);
        header.magic = first.getInt();
        if (header.magic != ESVOFileFormat.MAGIC_NUMBER) {
            throw new IOException("Invalid ESVO file: bad magic number 0x" + Integer.toHexString(header.magic));
        }
        header.version = first.getInt();
        if (header.version <= ESVOFileFormat.LAST_UNRECORDED_LAYOUT_VERSION) {
            throw new IOException(ESVOFileFormat.predatesUnifiedLayout(header.version));
        }
        if (header.version != ESVOFileFormat.VERSION_4) {
            throw new IOException("ESVO file version " + header.version + " is newer than this reader, which reads version "
                                  + ESVOFileFormat.VERSION_4);
        }

        ByteBuffer rest = ByteBuffer.allocate(ESVOFileFormat.HEADER_SIZE - 8);
        rest.order(ByteOrder.LITTLE_ENDIAN);
        fillBuffer(channel, rest);
        header.nodeCount = rest.getInt();
        header.nodeLayout = rest.getInt();
        header.metadataOffset = rest.getLong();
        header.metadataSize = rest.getLong();
        header.farPtrCount = rest.getInt();
        header.reserved2 = rest.getInt();

        if (header.nodeLayout != ESVOFileFormat.NODE_LAYOUT_UNIFIED) {
            throw new IOException("ESVO file records node layout " + header.nodeLayout + "; this reader reads layout "
                                  + ESVOFileFormat.NODE_LAYOUT_UNIFIED + " (unified)");
        }

        // Validate counts before any allocation
        validateCount("nodeCount", header.nodeCount, 12, fileSize, ESVOFileFormat.MAX_SAFE_NODE_COUNT);
        validateCount("farPtrCount", header.farPtrCount, 4, fileSize, ESVOFileFormat.MAX_SAFE_FAR_PTR_COUNT);
        // Combined data-section bound: node + far-pointer sections together must
        // fit within the file. Each per-field check above compares against the
        // whole file size, which would individually pass for a header that
        // over-claims one section at the expense of another; this catches that.
        long dataBytes = (long) header.nodeCount * 12 + (long) header.farPtrCount * 4;
        if (dataBytes > fileSize) {
            throw new IOException(
                    "Corrupt ESVO file: node+farPointer sections imply " + dataBytes
                    + " bytes but file is only " + fileSize + " bytes");
        }
        return header;
    }

    /**
     * Validate that {@code count} is non-negative, {@code count * bytesEach} fits in
     * a long without overflow, is within the file size, and does not exceed
     * {@code maxSafe}.
     */
    private static void validateCount(String field, int count, int bytesEach,
                                       long fileSize, int maxSafe) throws IOException {
        if (count < 0) {
            throw new IOException("Corrupt ESVO file: " + field + " is negative (" + count + ")");
        }
        if (count > maxSafe) {
            throw new IOException(
                    "Corrupt ESVO file: " + field + " " + count + " exceeds safety cap " + maxSafe);
        }
        long required = (long) count * bytesEach;
        if (required > fileSize) {
            throw new IOException(
                    "Corrupt ESVO file: " + field + " " + count + " implies " + required
                    + " bytes but file is only " + fileSize + " bytes");
        }
    }

    private void readNodes(FileChannel channel, ESVOOctreeData octree, ESVOFileFormat.Header header) throws IOException {
        readNodesSparse(channel, octree, header);
    }

    /** Read the sparse (index, childDescriptor, contourDescriptor) triples and the far pointers. */
    private void readNodesSparse(FileChannel channel, ESVOOctreeData octree,
                             ESVOFileFormat.Header header) throws IOException {
        int nodeCount = header.nodeCount;
        if (nodeCount > 0) {
            ByteBuffer buf = ByteBuffer.allocate(nodeCount * 12);
            buf.order(ByteOrder.LITTLE_ENDIAN);
            fillBuffer(channel, buf);
            for (int i = 0; i < nodeCount; i++) {
                int index = buf.getInt();
                int childDesc = buf.getInt();
                int contourDesc = buf.getInt();
                octree.setNode(index, new ESVONodeUnified(childDesc, contourDesc));
            }
        }

        // Far pointers
        int fpCount = header.farPtrCount;
        if (fpCount > 0) {
            ByteBuffer fpBuf = ByteBuffer.allocate(fpCount * 4);
            fpBuf.order(ByteOrder.LITTLE_ENDIAN);
            fillBuffer(channel, fpBuf);
            int[] fps = new int[fpCount];
            for (int i = 0; i < fpCount; i++) {
                fps[i] = fpBuf.getInt();
            }
            octree.setFarPointers(fps);
        }
    }

    private ESVOMetadata readMetadata(FileChannel channel, ESVOFileFormat.Header header)
            throws IOException {
        // validated before the allocation: the size is a long from the file, and (int) of it wraps
        long fileSize = channel.size();
        if (header.metadataSize < 0 || header.metadataOffset < ESVOFileFormat.HEADER_SIZE
            || header.metadataSize > fileSize - header.metadataOffset) {
            throw new IOException("Corrupt ESVO file: metadata of " + header.metadataSize + " bytes at offset " + header.metadataOffset
                                  + " does not lie within the file of " + fileSize + " bytes");
        }
        channel.position(header.metadataOffset);
        ByteBuffer buf = ByteBuffer.allocate((int) header.metadataSize);
        fillBuffer(channel, buf);
        ByteArrayInputStream bais = new ByteArrayInputStream(buf.array());
        try (ObjectInputStream ois = new ObjectInputStream(bais)) {
            // Restrict deserialization to the metadata class plus the JDK
            // collection / primitive wrappers it may transitively pull in.
            // Untrusted .esvo files would otherwise be a remote-code-
            // execution vector via standard ObjectInputStream gadget chains.
            ois.setObjectInputFilter(ObjectInputFilter.Config.createFilter(
                    "com.hellblazer.luciferase.esvo.io.ESVOMetadata;"
                    + "java.util.*;java.lang.*;java.time.*;java.math.*;"
                    + "javax.vecmath.*;!*"));
            return (ESVOMetadata) ois.readObject();
        } catch (ClassNotFoundException e) {
            throw new IOException("Failed to deserialize metadata", e);
        }
    }

    /**
     * Fill {@code buf} to capacity from {@code channel}, looping on short reads.
     * Throws {@link EOFException} if the channel is exhausted before the buffer
     * is full.
     */
    static void fillBuffer(FileChannel channel, ByteBuffer buf) throws IOException {
        while (buf.hasRemaining()) {
            int n = channel.read(buf);
            if (n < 0) {
                throw new EOFException(
                        "Unexpected end of ESVO file (need " + buf.remaining() + " more bytes)");
            }
        }
        buf.flip();
    }
}
