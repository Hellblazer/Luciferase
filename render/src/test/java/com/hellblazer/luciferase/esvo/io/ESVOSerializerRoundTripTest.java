package com.hellblazer.luciferase.esvo.io;

import com.hellblazer.luciferase.esvo.core.ESVONodeUnified;
import com.hellblazer.luciferase.esvo.core.ESVOOctreeData;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Round-trip and security tests for ESVOSerializer / ESVODeserializer (VERSION_4).
 *
 * Covers Luciferase-7wzml.24 (farPointers round-trip),
 *        Luciferase-7wzml.25 (sparse format — size O(actual node count)),
 *        Luciferase-7wzml.66 (corrupt-header DoS defence + truncated-file EOF).
 */
class ESVOSerializerRoundTripTest {

    @TempDir
    Path tmp;

    // -------------------------------------------------------------------------
    // 7wzml.24 — farPointers round-trip (isFar() nodes resolve identically)
    // -------------------------------------------------------------------------

    @Test
    void farPointers_roundTrip_byteIdenticalAndChildResolutionPreserved() throws IOException {
        ESVOOctreeData octree = new ESVOOctreeData(1024);

        // Node 0: normal node with children
        ESVONodeUnified root = new ESVONodeUnified();
        root.setChildMask(0b00000011);  // children 0 and 1
        root.setChildPtr(1);
        root.setFar(false);
        octree.setNode(0, root);

        // Node 1: a far-pointer node — childPtr is an index into farPointers[]
        ESVONodeUnified farNode = new ESVONodeUnified();
        farNode.setChildMask(0b00000001);
        farNode.setChildPtr(0);          // index 0 in farPointers
        farNode.setFar(true);
        octree.setNode(1, farNode);

        // Node at index 500 — reachable via farPointers[0]
        ESVONodeUnified distant = new ESVONodeUnified();
        distant.setChildMask(0b00000000); // leaf
        octree.setNode(500, distant);

        // farPointers[0] = relative offset from node-1 to node-500 = 499
        int[] farPtrs = { 499 };
        octree.setFarPointers(farPtrs);

        Path file = tmp.resolve("far.esvo");
        try (ESVOSerializer ser = new ESVOSerializer()) {
            ser.serialize(octree, file);
        }

        ESVODeserializer deser = new ESVODeserializer();
        ESVOOctreeData loaded = deser.deserialize(file);

        // farPointers byte-identical
        assertArrayEquals(farPtrs, loaded.getFarPointers(),
                "getFarPointers() must be byte-identical after round-trip");

        // isFar() node still present
        ESVONodeUnified reloaded = loaded.getNode(1);
        assertNotNull(reloaded, "Far node must survive round-trip");
        assertTrue(reloaded.isFar(), "isFar() must be true after round-trip");

        // Child resolution identical pre and post load
        int[] fpBefore = octree.getFarPointers();
        int[] fpAfter  = loaded.getFarPointers();
        int childBefore = octree.getNode(1).getChildIndex(0, 1, fpBefore);
        int childAfter  = loaded.getNode(1).getChildIndex(0, 1, fpAfter);
        assertEquals(childBefore, childAfter,
                "Child resolution via farPointers must be identical pre/post round-trip");
        assertEquals(500, childAfter, "Far child must resolve to node 500");
    }

    // -------------------------------------------------------------------------
    // 7wzml.25 — sparse format: huge-index node serialises O(actual node count)
    // -------------------------------------------------------------------------

    @Test
    void sparseOctree_hugeIndex_serializedSizeIsConstantNotProportionalToMaxIndex() throws IOException {
        ESVOOctreeData octree = new ESVOOctreeData(1024);

        // A single node at a very large index — was previously O(1_000_001 * 12 B) = ~12 MB
        int hugeIndex = 1_000_000;
        ESVONodeUnified node = new ESVONodeUnified();
        node.setChildMask(0b00000001);
        octree.setNode(hugeIndex, node);

        Path file = tmp.resolve("sparse.esvo");
        try (ESVOSerializer ser = new ESVOSerializer()) {
            ser.serialize(octree, file);
        }

        long fileSize = Files.size(file);
        // Header (40) + 1 node triple (12) = 52 bytes — allow generous headroom but nowhere near 12 MB
        assertTrue(fileSize < 1024,
                "Sparse octree file size must be O(actual node count), was " + fileSize + " bytes");

        // Round-trip: present and absent indices preserved
        ESVODeserializer deser = new ESVODeserializer();
        ESVOOctreeData loaded = deser.deserialize(file);

        assertNotNull(loaded.getNode(hugeIndex),
                "Node at huge index must survive round-trip");
        assertNull(loaded.getNode(0),
                "Absent index 0 must not be materialised after round-trip");
        assertNull(loaded.getNode(500000),
                "Absent index 500000 must not be materialised after round-trip");
        assertEquals(1, loaded.getNodeCount(),
                "Only 1 node should be present after round-trip");
    }

    @Test
    void sparseOctree_multipleNodes_presentAndAbsentIndicesPreserved() throws IOException {
        ESVOOctreeData octree = new ESVOOctreeData(4096);
        // Insert at non-contiguous indices
        int[] presentIndices = { 0, 7, 42, 1000, 9999 };
        for (int idx : presentIndices) {
            ESVONodeUnified n = new ESVONodeUnified();
            n.setChildMask((byte) (idx & 0xFF));
            octree.setNode(idx, n);
        }

        Path file = tmp.resolve("multi.esvo");
        try (ESVOSerializer ser = new ESVOSerializer()) {
            ser.serialize(octree, file);
        }

        ESVODeserializer deser = new ESVODeserializer();
        ESVOOctreeData loaded = deser.deserialize(file);

        assertEquals(presentIndices.length, loaded.getNodeCount());
        for (int idx : presentIndices) {
            assertNotNull(loaded.getNode(idx), "Node at " + idx + " must survive");
        }
        // Absent gaps
        assertNull(loaded.getNode(1), "Gap index 1 must be absent");
        assertNull(loaded.getNode(500), "Gap index 500 must be absent");
    }

    // -------------------------------------------------------------------------
    // 7wzml.66 — malformed header: corrupt nodeCount → IOException not OOM/NPE
    // -------------------------------------------------------------------------

    @Test
    void malformedHeader_nodeCountNearMaxInt_throwsIOExceptionNotOOM() throws IOException {
        Path file = tmp.resolve("corrupt_large.esvo");
        writeCorruptHeader(file, Integer.MAX_VALUE, ESVOFileFormat.VERSION_4);

        ESVODeserializer deser = new ESVODeserializer();
        IOException ex = assertThrows(IOException.class, () -> deser.deserialize(file),
                "Corrupt nodeCount near MAX_VALUE must throw IOException, not OOM");
        // Must not be NegativeArraySizeException or OutOfMemoryError wrapped in IOE
        assertFalse(ex.getCause() instanceof NegativeArraySizeException,
                "Must not be NegativeArraySizeException");
        assertFalse(ex.getCause() instanceof OutOfMemoryError,
                "Must not be OutOfMemoryError");
    }

    @Test
    void malformedHeader_nodeCountNegative_throwsIOException() throws IOException {
        Path file = tmp.resolve("corrupt_neg.esvo");
        writeCorruptHeader(file, -1, ESVOFileFormat.VERSION_4);

        ESVODeserializer deser = new ESVODeserializer();
        assertThrows(IOException.class, () -> deser.deserialize(file),
                "Negative nodeCount must throw IOException");
    }

    @Test
    void malformedHeader_nodeCountExceedsSafeCap_throwsIOException() throws IOException {
        Path file = tmp.resolve("corrupt_cap.esvo");
        // Just over the safety cap — file is otherwise tiny
        writeCorruptHeader(file, ESVOFileFormat.MAX_SAFE_NODE_COUNT + 1, ESVOFileFormat.VERSION_4);

        ESVODeserializer deser = new ESVODeserializer();
        assertThrows(IOException.class, () -> deser.deserialize(file),
                "nodeCount exceeding safety cap must throw IOException");
    }

    // -------------------------------------------------------------------------
    // 7wzml.66 — truncated file → EOFException (not silent stale-buffer parse)
    // -------------------------------------------------------------------------

    @Test
    void truncatedFile_throwsIOException() throws IOException {
        // Build a valid file then truncate it mid-node-section
        ESVOOctreeData octree = new ESVOOctreeData(1024);
        for (int i = 0; i < 10; i++) {
            octree.setNode(i, new ESVONodeUnified());
        }
        Path full = tmp.resolve("full.esvo");
        try (ESVOSerializer ser = new ESVOSerializer()) {
            ser.serialize(octree, full);
        }

        // Truncate after header but before all nodes are written
        long truncateAt = ESVOFileFormat.HEADER_SIZE + 6; // mid-way through first node triple
        Path truncated = tmp.resolve("truncated.esvo");
        Files.write(truncated, Files.readAllBytes(full));
        try (FileChannel fc = FileChannel.open(truncated, StandardOpenOption.WRITE)) {
            fc.truncate(truncateAt);
        }

        ESVODeserializer deser = new ESVODeserializer();
        // Truncation is caught at validateCount (nodeCount*12 > fileSize) or at fillBuffer (EOFException).
        // Either way the result is an IOException — never a silent stale-buffer parse or OOM.
        assertThrows(IOException.class, () -> deser.deserialize(truncated),
                "Truncated file must throw IOException (or EOFException), not parse stale zeroes");
    }

    @Test
    void truncatedFileMidNodeSection_throwsEOFException() throws IOException {
        // Write a *valid* header with nodeCount=1 but then write only 6 of the 12 node bytes.
        // The validateCount check passes (header claims 1 node = 12 bytes, file is just big enough
        // to look plausible at header-read time), but the fillBuffer loop hits EOF.
        Path file = tmp.resolve("mid_truncated.esvo");
        int headerSize = ESVOFileFormat.HEADER_SIZE;
        // Fabricate a header that claims 1 node but we only write partial data
        ByteBuffer hdr = ByteBuffer.allocate(headerSize).order(ByteOrder.LITTLE_ENDIAN);
        hdr.putInt(ESVOFileFormat.MAGIC_NUMBER);
        hdr.putInt(ESVOFileFormat.VERSION_4);
        hdr.putInt(1);   // nodeCount = 1 — 12 bytes of node data expected
        hdr.putInt(ESVOFileFormat.NODE_LAYOUT_UNIFIED);   // nodeLayout
        hdr.putLong(0L); // metadataOffset
        hdr.putLong(0L); // metadataSize
        hdr.putInt(0);   // farPtrCount
        hdr.putInt(0);   // reserved2
        hdr.flip();
        // Write header + only 6 bytes of node data (partial triple)
        ByteBuffer partial = ByteBuffer.allocate(headerSize + 6).order(ByteOrder.LITTLE_ENDIAN);
        partial.put(hdr);
        partial.putInt(42);  // index
        partial.putShort((short) 0); // only 6 of 12 bytes
        partial.flip();
        try (FileChannel fc = FileChannel.open(file,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            fc.write(partial);
        }

        ESVODeserializer deser = new ESVODeserializer();
        assertThrows(EOFException.class, () -> deser.deserialize(file),
                "Partial node section must throw EOFException");
    }

    // -------------------------------------------------------------------------
    // fillBuffer helper — unit test the loop boundary
    // -------------------------------------------------------------------------

    @Test
    void fillBuffer_shortChannelThrowsEOFException() throws IOException {
        // Write only 4 bytes then try to fill an 8-byte buffer
        Path tiny = tmp.resolve("tiny.bin");
        Files.write(tiny, new byte[] { 1, 2, 3, 4 });

        try (FileChannel ch = FileChannel.open(tiny, StandardOpenOption.READ)) {
            ByteBuffer buf = ByteBuffer.allocate(8);
            assertThrows(EOFException.class, () -> ESVODeserializer.fillBuffer(ch, buf));
        }
    }

    // -------------------------------------------------------------------------
    // 7wzml.156 — serializeWithMetadata / deserializeWithMetadata round-trip
    // -------------------------------------------------------------------------

    @Test
    void serializeWithMetadata_roundTrip_metadataPreservedExactly() throws IOException {
        ESVOOctreeData octree = new ESVOOctreeData(1024);
        ESVONodeUnified node = new ESVONodeUnified();
        node.setChildMask(0b00001111);
        octree.setNode(5, node);

        ESVOMetadata meta = new ESVOMetadata();
        meta.setOctreeDepth(7);
        meta.setNodeCount(1);
        meta.addCustomProperty("scene", "test-scene");
        meta.addCustomProperty("author", "unit-test");

        Path file = tmp.resolve("meta.esvo");
        try (ESVOSerializer ser = new ESVOSerializer()) {
            ser.serializeWithMetadata(octree, meta, file);
        }

        ESVODeserializer deser = new ESVODeserializer();
        ESVODeserializer.Result result = deser.deserializeWithMetadata(file);

        assertNotNull(result.octree, "octree must be non-null");
        assertNotNull(result.metadata, "metadata must be present");

        assertEquals(7, result.metadata.getOctreeDepth(), "octreeDepth must round-trip");
        assertEquals(1, result.metadata.getNodeCount(), "nodeCount must round-trip");
        assertEquals("test-scene", result.metadata.getCustomProperty("scene"),
                "custom property 'scene' must round-trip");
        assertEquals("unit-test", result.metadata.getCustomProperty("author"),
                "custom property 'author' must round-trip");

        // Node content must also round-trip
        assertNotNull(result.octree.getNode(5), "node at index 5 must survive");
    }

    @Test
    void serializeWithMetadata_headerRewrite_metadataOffsetPointsAfterDataSections()
            throws IOException {
        // Verify that the rewritten header's metadataOffset is consistent with the
        // actual file layout: header (40) + nodeCount*12 + farPtrCount*4 = data end.
        ESVOOctreeData octree = new ESVOOctreeData(512);
        for (int i = 0; i < 3; i++) {
            octree.setNode(i, new ESVONodeUnified());
        }
        octree.setFarPointers(new int[]{ 10, 20 }); // 2 far pointers

        ESVOMetadata meta = new ESVOMetadata();
        meta.setOctreeDepth(4);

        Path file = tmp.resolve("layout.esvo");
        try (ESVOSerializer ser = new ESVOSerializer()) {
            ser.serializeWithMetadata(octree, meta, file);
        }

        // Re-read header manually to verify metadataOffset
        java.nio.ByteBuffer hdr = java.nio.ByteBuffer.allocate(ESVOFileFormat.HEADER_SIZE);
        hdr.order(java.nio.ByteOrder.LITTLE_ENDIAN);
        try (java.nio.channels.FileChannel fc = java.nio.channels.FileChannel.open(
                file, java.nio.file.StandardOpenOption.READ)) {
            ESVODeserializer.fillBuffer(fc, hdr);
        }
        hdr.getInt(); // magic
        hdr.getInt(); // version
        int nodeCount = hdr.getInt();
        hdr.getInt(); // reserved
        long metadataOffset = hdr.getLong();
        hdr.getLong(); // metadataSize
        int farPtrCount = hdr.getInt();

        long expectedOffset = ESVOFileFormat.HEADER_SIZE
                + (long) nodeCount * 12
                + (long) farPtrCount * 4;

        assertEquals(expectedOffset, metadataOffset,
                "metadataOffset in rewritten header must equal header + node + farPtr bytes");
    }

    // -------------------------------------------------------------------------
    // The version and the node layout in the header (Luciferase-r8jrw)
    // -------------------------------------------------------------------------

    @Test
    void aFileIsWrittenAsVersion4WithTheUnifiedNodeLayoutInItsHeader() throws IOException {
        var octree = new ESVOOctreeData(16);
        octree.setNode(0, new ESVONodeUnified());
        Path file = tmp.resolve("v4.esvo");
        try (ESVOSerializer ser = new ESVOSerializer()) {
            ser.serialize(octree, file);
        }
        var header = ByteBuffer.wrap(Files.readAllBytes(file)).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(ESVOFileFormat.MAGIC_NUMBER, header.getInt(0));
        assertEquals(4, header.getInt(4), "version");
        assertEquals(1, header.getInt(8), "nodeCount");
        assertEquals(ESVOFileFormat.NODE_LAYOUT_UNIFIED, header.getInt(12), "nodeLayout");
        assertEquals(4, ESVOFileFormat.detectVersion(file));

        var withMetadata = tmp.resolve("v4meta.esvo");
        try (ESVOSerializer ser = new ESVOSerializer()) {
            ser.serializeWithMetadata(octree, new ESVOMetadata(), withMetadata);
        }
        var rewritten = ByteBuffer.wrap(Files.readAllBytes(withMetadata)).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(4, rewritten.getInt(4), "version after the header rewrite");
        assertEquals(ESVOFileFormat.NODE_LAYOUT_UNIFIED, rewritten.getInt(12), "nodeLayout after the header rewrite");
    }

    /**
     * Files of versions 1 to 3 recorded no node layout, and the builder numbered children in hash-map order until 2026-12-20
     * (a version 3 file since then holds the unified layout, which the file cannot say): they are refused, whatever follows the
     * header (a header of the size of its version, one node).
     */
    @Test
    void filesOfVersions1To3AreRefusedAsPredatingTheUnifiedLayout() throws IOException {
        int[] headerSizes = {16, 32, 40};
        for (int version = 1; version <= 3; version++) {
            Path file = tmp.resolve("old" + version + ".esvo");
            var buf = ByteBuffer.allocate(headerSizes[version - 1] + 12).order(ByteOrder.LITTLE_ENDIAN);
            buf.putInt(ESVOFileFormat.MAGIC_NUMBER).putInt(version).putInt(1).putInt(0);
            buf.position(headerSizes[version - 1]);
            buf.putInt(0).putInt(0).putInt(0);       // a node
            Files.write(file, buf.array());

            final int v = version;
            var deser = new ESVODeserializer();
            var e = assertThrows(IOException.class, () -> deser.deserialize(file), "version " + v);
            assertTrue(e.getMessage().contains("version " + v) && e.getMessage().contains("does not record its node layout")
                       && e.getMessage().contains("2026-12-20") && e.getMessage().contains("Rebuild it from its source"), e.getMessage());
            assertThrows(IOException.class, () -> deser.deserializeWithMetadata(file), "version " + v + " with metadata");
        }
    }

    @Test
    void aNewerVersionAndAnotherNodeLayoutAreRefusedByName() throws IOException {
        Path newer = tmp.resolve("v5.esvo");
        writeCorruptHeader(newer, 0, 5);
        var e = assertThrows(IOException.class, () -> new ESVODeserializer().deserialize(newer));
        assertTrue(e.getMessage().contains("version 5") && e.getMessage().contains("newer"), e.getMessage());

        Path layout = tmp.resolve("layout2.esvo");
        var buf = ByteBuffer.allocate(ESVOFileFormat.HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(ESVOFileFormat.MAGIC_NUMBER).putInt(ESVOFileFormat.VERSION_4).putInt(0).putInt(2);
        Files.write(layout, buf.array());
        var e2 = assertThrows(IOException.class, () -> new ESVODeserializer().deserialize(layout));
        assertTrue(e2.getMessage().contains("node layout 2"), e2.getMessage());
    }

    /** A header of the current version with the given metadata location, then {@code body} bytes of nothing. */
    private static void writeHeaderWithMetadata(Path file, long offset, long size, int body) throws IOException {
        var buf = ByteBuffer.allocate(ESVOFileFormat.HEADER_SIZE + body).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(ESVOFileFormat.MAGIC_NUMBER).putInt(ESVOFileFormat.VERSION_4).putInt(0).putInt(ESVOFileFormat.NODE_LAYOUT_UNIFIED);
        buf.putLong(offset).putLong(size).putInt(0).putInt(0);
        Files.write(file, buf.array());
    }

    /**
     * The metadata size is a long in the file and was cast to int for the allocation: a negative one threw an unrelated
     * exception, and one of 4 GB + n allocated n. Each is refused before any allocation, naming the file's size.
     */
    @Test
    void aMetadataSectionThatIsNegativeOrBeyondTheFileIsRefused() throws IOException {
        long[][] cases = { { ESVOFileFormat.HEADER_SIZE, -1 }, { ESVOFileFormat.HEADER_SIZE, Long.MIN_VALUE }, { ESVOFileFormat.HEADER_SIZE, 1L << 32 },
                           { ESVOFileFormat.HEADER_SIZE, (1L << 32) + 8 }, { ESVOFileFormat.HEADER_SIZE, Long.MAX_VALUE },
                           { ESVOFileFormat.HEADER_SIZE, 101 }, { Long.MAX_VALUE, 8 }, { 8, 8 }, { -5, 8 }, { 140, 1 } };
        for (var c : cases) {
            Path file = tmp.resolve("meta" + c[0] + "_" + c[1] + ".esvo");
            writeHeaderWithMetadata(file, c[0], c[1], 100);
            var e = assertThrows(IOException.class, () -> new ESVODeserializer().deserializeWithMetadata(file), "offset " + c[0] + " size " + c[1]);
            assertTrue(e.getMessage().contains("metadata") && e.getMessage().contains("140 bytes"), e.getMessage());
            // read without the metadata, the same file is read: it holds no nodes
            new ESVODeserializer().deserialize(file);
        }
        // a section that fits is read as before: here it is not an object stream, so it fails there, not on its bounds
        Path fits = tmp.resolve("metafits.esvo");
        writeHeaderWithMetadata(fits, ESVOFileFormat.HEADER_SIZE, 100, 100);
        var e = assertThrows(IOException.class, () -> new ESVODeserializer().deserializeWithMetadata(fits));
        assertFalse(e.getMessage() != null && e.getMessage().contains("does not lie within the file"), e.getMessage());
    }

    /**
     * The header says the nodes are in the unified layout. Data whose walk from node 0 meets a child slot that names no node
     * is not in it, and neither is a node reached twice: they are refused, by both serialize methods, and no file is left
     * that says otherwise.
     */
    @Test
    void dataThatIsNotInTheUnifiedLayoutIsNotStampedAsIt() throws IOException {
        // the root has one child (slot 0, child mask 0x01) at offset 1, which the data does not hold
        var dangling = new ESVOOctreeData(16);
        var root = new ESVONodeUnified();
        root.setValid(true);
        root.setChildMask(0x01);
        root.setChildPtr(1);
        dangling.setNode(0, root);
        Path file = tmp.resolve("dangling.esvo");
        try (var ser = new ESVOSerializer()) {
            var e = assertThrows(IllegalArgumentException.class, () -> ser.serialize(dangling, file));
            assertTrue(e.getMessage().contains("unified layout") && e.getMessage().contains("1 child slots that name no node"), e.getMessage());
            assertThrows(IllegalArgumentException.class, () -> ser.serializeWithMetadata(dangling, new ESVOMetadata(), file));
        }
        assertFalse(Files.exists(file), "nothing is written for a refused tree");

        // a tree the builder wrote passes, as it did
        try (var builder = new com.hellblazer.luciferase.esvo.core.OctreeBuilder(3);
             var ser = new ESVOSerializer()) {
            var tree = builder.buildFromVoxels(java.util.List.of(new com.hellblazer.luciferase.geometry.Point3i(1, 2, 3),
                                                                 new com.hellblazer.luciferase.geometry.Point3i(4, 5, 6)), 3);
            ser.serialize(tree, tmp.resolve("tree.esvo"));
            assertEquals(tree.getNodeCount(), new ESVODeserializer().deserialize(tmp.resolve("tree.esvo")).getNodeCount());
        }
    }

    /**
     * {@code OctreeBuilder.serialize(ByteBuffer)} wrote the ESVO magic and then the maximum depth where the file format has its
     * version: a reader of it took a depth of 4 for version 4. It writes nothing now and says where the real writer is.
     */
    @Test
    void theBuildersBufferSerializeWritesNothingAndPointsToTheSerializer() {
        try (var builder = new com.hellblazer.luciferase.esvo.core.OctreeBuilder(4)) {
            var buffer = ByteBuffer.allocate(64);
            var e = assertThrows(UnsupportedOperationException.class, () -> builder.serialize(buffer));
            assertTrue(e.getMessage().contains("ESVOSerializer.serialize"), e.getMessage());
            assertEquals(0, buffer.position(), "nothing was written");
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    /**
     * Write a minimal header with the given nodeCount so the deserializer
     * hits the validation check before any large allocation.
     */
    private static void writeCorruptHeader(Path file, int nodeCount, int version) throws IOException {
        // the header of the current version
        int headerSize = ESVOFileFormat.HEADER_SIZE;
        ByteBuffer buf = ByteBuffer.allocate(headerSize).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(ESVOFileFormat.MAGIC_NUMBER); // magic
        buf.putInt(version);                      // version
        buf.putInt(nodeCount);                    // nodeCount — intentionally corrupt
        buf.putInt(ESVOFileFormat.NODE_LAYOUT_UNIFIED); // nodeLayout
        buf.putLong(0L);                          // metadataOffset
        buf.putLong(0L);                          // metadataSize
        buf.putInt(0);                            // farPtrCount
        buf.putInt(0);                            // reserved2
        buf.flip();
        Files.write(file, new byte[0]); // create
        try (FileChannel fc = FileChannel.open(file, StandardOpenOption.WRITE)) {
            fc.write(buf);
        }
    }
}
