package com.hellblazer.luciferase.esvo.io;

import com.hellblazer.luciferase.esvo.core.ESVOOctreeData;
import com.hellblazer.luciferase.esvo.core.ESVONodeUnified;
import com.hellblazer.luciferase.resource.UnifiedResourceManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Serializer for ESVO octree data with resource management.
 *
 * <p>Writes VERSION_4: sparse (index, node) pairs + farPointers section, with the node layout in the header.
 * Files of versions 1 to 3 are refused by {@link ESVODeserializer}.
 */
public class ESVOSerializer implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(ESVOSerializer.class);

    private final UnifiedResourceManager resourceManager;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicLong totalBytesWritten = new AtomicLong(0);
    private final List<ByteBuffer> allocatedBuffers = new ArrayList<>();

    public ESVOSerializer() {
        this.resourceManager = UnifiedResourceManager.getInstance();
        log.debug("ESVOSerializer created, writing version {}", ESVOFileFormat.VERSION_4);
    }

    /**
     * Serialize octree data to file as VERSION_4.
     */
    public void serialize(ESVOOctreeData octree, Path outputFile) throws IOException {
        ensureNotClosed();
        checkUnifiedLayout(octree);

        try (FileChannel channel = FileChannel.open(outputFile,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {

            int[] indices = octree.getNodeIndices();
            int[] farPointers = octree.getFarPointers();

            ESVOFileFormat.Header header = new ESVOFileFormat.Header();
            header.nodeCount = indices.length;            // true sparse count
            header.farPtrCount = farPointers.length;

            ByteBuffer headerBuffer = allocateBuffer(header.getHeaderSize(), "header");
            headerBuffer.order(ByteOrder.LITTLE_ENDIAN);
            writeHeader(headerBuffer, header);
            headerBuffer.flip();
            totalBytesWritten.addAndGet(channel.write(headerBuffer));

            writeNodes(channel, octree, indices);
            writeFarPointers(channel, farPointers);

            log.info("Serialized {} nodes ({} far-ptrs) to {}, {} bytes",
                    indices.length, farPointers.length, outputFile, totalBytesWritten.get());
        }
    }

    /**
     * Serialize with metadata appended after node and far-pointer sections.
     *
     * <h2>Header-rewrite layout guarantee</h2>
     * <pre>
     * Byte 0: Header (VERSION_4 = 40 bytes) — written twice:
     *   Pass 1: metadataOffset=0 / metadataSize=0 (placeholder)
     *   Pass 2: metadataOffset=actual, metadataSize=actual (rewrite via fresh buffer)
     * After header: node section + far-pointer section + metadata section
     * </pre>
     * The rewrite uses a <em>freshly allocated</em> buffer sized from
     * {@code header.getHeaderSize()} to avoid any dependency on the original
     * buffer's capacity or position state.
     */
    public void serializeWithMetadata(ESVOOctreeData octree, ESVOMetadata metadata, Path outputFile)
            throws IOException {
        ensureNotClosed();
        checkUnifiedLayout(octree);

        try (FileChannel channel = FileChannel.open(outputFile,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {

            int[] indices = octree.getNodeIndices();
            int[] farPointers = octree.getFarPointers();

            ESVOFileFormat.Header header = new ESVOFileFormat.Header();
            header.nodeCount = indices.length;
            header.farPtrCount = farPointers.length;

            // Pass 1: write placeholder header (metadataOffset/Size still 0)
            int headerSize = header.getHeaderSize(); // HEADER_SIZE = 40
            ByteBuffer headerBuffer = allocateBuffer(headerSize, "header");
            headerBuffer.order(ByteOrder.LITTLE_ENDIAN);
            writeHeader(headerBuffer, header);
            headerBuffer.flip();
            totalBytesWritten.addAndGet(channel.write(headerBuffer));

            writeNodes(channel, octree, indices);
            writeFarPointers(channel, farPointers);

            // Serialize metadata using Java object serialization.
            // ESVOMetadata implements Serializable and is version-stable via
            // its explicit serialVersionUID.  The deserializer applies an
            // ObjectInputFilter allow-list (ESVOMetadata + JDK types) to
            // guard against gadget-chain exploits on untrusted files.
            long metadataOffset = channel.position();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (ObjectOutputStream oos = new ObjectOutputStream(baos)) {
                oos.writeObject(metadata);
            }
            byte[] metadataBytes = baos.toByteArray();
            channel.write(ByteBuffer.wrap(metadataBytes));

            // Pass 2: rewrite header at position 0 with exact metadata location.
            // Allocate a fresh buffer (same size) so that no state from the
            // first write (position, limit, capacity assumptions) can bleed in.
            header.metadataOffset = metadataOffset;
            header.metadataSize = metadataBytes.length;
            ByteBuffer rewriteBuffer = ByteBuffer.allocate(headerSize);
            rewriteBuffer.order(ByteOrder.LITTLE_ENDIAN);
            writeHeader(rewriteBuffer, header);
            rewriteBuffer.flip();
            channel.position(0);
            channel.write(rewriteBuffer);
        }
    }

    // -------------------------------------------------------------------------
    // Private helpers
    // -------------------------------------------------------------------------

    /**
     * The header says the nodes are in the unified layout, so a tree whose walk from node 0 meets a child slot that names no
     * node, or one node twice, is refused: it is not in that layout, and a file that said it was would be read as a tree.
     * Data with no node 0 (a sparse set of nodes, which the loader accepts) has no walk and passes. A tree whose children
     * are in the wrong order among their siblings walks cleanly and passes: nothing in the data tells.
     *
     * @throws IllegalArgumentException when the walk meets such a slot
     */
    private static void checkUnifiedLayout(ESVOOctreeData octree) {
        if (octree.getNode(0) == null || !octree.getNode(0).isValid()) {
            return;
        }
        var shape = octree.shape();
        if (shape.invalidEdges() > 0 || shape.revisits() > 0) {
            throw new IllegalArgumentException("the nodes are not in the unified layout the file would record: a walk from node 0 meets "
                                               + shape.invalidEdges() + " child slots that name no node and " + shape.revisits()
                                               + " that lead to a node already reached");
        }
    }

    private void writeHeader(ByteBuffer buffer, ESVOFileFormat.Header header) {
        buffer.putInt(header.magic);
        buffer.putInt(header.version);
        buffer.putInt(header.nodeCount);
        buffer.putInt(header.nodeLayout);

        buffer.putLong(header.metadataOffset);
        buffer.putLong(header.metadataSize);
        buffer.putInt(header.farPtrCount);
        buffer.putInt(header.reserved2);
    }

    /**
     * Write sparse (index, childDescriptor, contourDescriptor) triples — 12 bytes each.
     * Only actually-present nodes are written; no zero-padding for gaps.
     */
    private void writeNodes(FileChannel channel, ESVOOctreeData octree, int[] indices)
            throws IOException {
        if (indices.length == 0) {
            return;
        }
        ByteBuffer buf = allocateBuffer(indices.length * 12, "nodes");
        buf.order(ByteOrder.LITTLE_ENDIAN);
        for (int idx : indices) {
            ESVONodeUnified node = octree.getNode(idx);
            buf.putInt(idx);
            buf.putInt(node.getChildDescriptor());
            buf.putInt(node.getContourDescriptor());
        }
        buf.flip();
        totalBytesWritten.addAndGet(channel.write(buf));
    }

    /**
     * Write the far-pointer array (4 bytes per entry).
     */
    private void writeFarPointers(FileChannel channel, int[] farPointers) throws IOException {
        if (farPointers.length == 0) {
            return;
        }
        ByteBuffer buf = allocateBuffer(farPointers.length * 4, "farPointers");
        buf.order(ByteOrder.LITTLE_ENDIAN);
        for (int fp : farPointers) {
            buf.putInt(fp);
        }
        buf.flip();
        totalBytesWritten.addAndGet(channel.write(buf));
    }

    private ByteBuffer allocateBuffer(int size, String name) {
        ByteBuffer buffer = resourceManager.allocateMemory(size);
        allocatedBuffers.add(buffer);
        log.trace("Allocated {} buffer of {} bytes", name, size);
        return buffer;
    }

    public long getTotalBytesWritten() {
        return totalBytesWritten.get();
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            log.debug("Closing ESVOSerializer, releasing {} buffers", allocatedBuffers.size());
            for (ByteBuffer buffer : allocatedBuffers) {
                try {
                    resourceManager.releaseMemory(buffer);
                } catch (Exception e) {
                    log.error("Error releasing buffer", e);
                }
            }
            allocatedBuffers.clear();
            log.info("ESVOSerializer closed. Total bytes written: {}", totalBytesWritten.get());
        }
    }

    private void ensureNotClosed() {
        if (closed.get()) {
            throw new IllegalStateException("ESVOSerializer has been closed");
        }
    }
}