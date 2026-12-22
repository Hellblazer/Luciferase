package com.hellblazer.luciferase.esvo.io;

import com.hellblazer.luciferase.esvo.core.ESVONodeUnified;
import com.hellblazer.luciferase.sparse.io.SparseVoxelIOUtils;

import java.io.IOException;
import java.nio.file.Path;

/**
 * File format definitions and utilities for ESVO serialization.
 *
 * <h2>Version history</h2>
 * <ul>
 *   <li>VERSION_1 (16 B header), VERSION_2 (32 B header), VERSION_3 (40 B header): the layout of the nodes was not
 *       recorded. {@code OctreeBuilder} numbered the children of a node in hash-map order until 2026-12-20, so in a file
 *       written before then a node's children are not where {@code ESVONodeUnified} puts them, and the order cannot be
 *       recovered from the file. A version-3 file written since holds the unified layout but cannot be told from those.
 *       All three are refused (Luciferase-r8jrw), not converted.</li>
 *   <li>VERSION_4 (40 B header): as VERSION_3, with the {@code reserved} word at offset 12 now the node layout, and
 *       the nodes in the unified layout. Current.</li>
 * </ul>
 *
 * <h2>VERSION_4 on-disk layout</h2>
 * <pre>
 * Header (40 bytes, little-endian):
 *   magic          int32   0x4553564F ("ESVO")
 *   version        int32   4
 *   nodeCount      int32   actual stored node count (sparse count, NOT max-index+1)
 *   nodeLayout     int32   1 = unified (see NODE_LAYOUT_UNIFIED)
 *   metadataOffset int64   byte offset of metadata section (0 = absent)
 *   metadataSize   int64   metadata section length in bytes (0 = absent)
 *   farPtrCount    int32   number of far-pointer entries (0 = no far pointers)
 *   reserved2      int32   0
 *
 * Node section (nodeCount * 12 bytes):
 *   For each stored node, in ascending index order:
 *     nodeIndex      int32   sparse index in the octree map
 *     childDescriptor int32  raw child descriptor word
 *     contourDescriptor int32 raw contour descriptor word
 *
 * FarPointer section (farPtrCount * 4 bytes, immediately after node section):
 *   farPointers[0..farPtrCount-1]  int32 each entry
 *
 * Metadata section (metadataSize bytes at metadataOffset):
 *   Java-serialized ESVOMetadata object
 * </pre>
 *
 * <h2>The unified node layout (nodeLayout 1)</h2>
 * Child descriptor: leaf mask in bits 0-7, child mask in bits 8-15, far flag in bit 16, child pointer in bits 17-30
 * (14 bits), valid flag in bit 31. The child in slot c of a node at index i is at {@code i + pointer +
 * popcount(childMask & ((1 << c) - 1))}, the pointer coming through the far-pointer table when the far flag is set.
 */
public class ESVOFileFormat {

    // Magic number: "ESVO" in ASCII
    public static final int MAGIC_NUMBER = 0x4553564F;

    /** The version this code writes and reads. */
    public static final int VERSION_4 = 4;

    /** The newest version that does not record its node layout; files of versions 1 to 3 are refused. */
    public static final int LAST_UNRECORDED_LAYOUT_VERSION = 3;

    /** The node layout of {@link ESVONodeUnified}, described above. */
    public static final int NODE_LAYOUT_UNIFIED = 1;

    /** The size of the header in bytes. */
    public static final int HEADER_SIZE = 40;

    /** Maximum sane node count accepted from an untrusted file (16 M nodes ~ 192 MB). */
    public static final int MAX_SAFE_NODE_COUNT = 16_000_000;

    /** Maximum sane far-pointer count accepted from an untrusted file. */
    public static final int MAX_SAFE_FAR_PTR_COUNT = 16_000_000;

    /**
     * Detect the version of an ESVO file
     */
    public static int detectVersion(Path file) throws IOException {
        return SparseVoxelIOUtils.detectVersion(file, MAGIC_NUMBER);
    }

    /** The message for a file of version 1 to 3. */
    public static String predatesUnifiedLayout(int version) {
        return "ESVO file version " + version + " does not record its node layout (version " + VERSION_4 + " does): files written"
               + " before 2026-12-20 number the children of a node in hash-map order, which cannot be undone, and a version 3 file"
               + " written since holds the unified layout but cannot be told from them. Rebuild it from its source.";
    }

    /** The file header. */
    public static class Header {
        public int magic;
        public int version;
        /** The number of nodes stored (sparse count). */
        public int nodeCount;
        /** The layout of the nodes: {@link #NODE_LAYOUT_UNIFIED}. */
        public int nodeLayout;
        public long metadataOffset;
        public long metadataSize;
        public int farPtrCount;
        public int reserved2;

        public Header() {
            this.magic = MAGIC_NUMBER;
            this.version = VERSION_4;
            this.nodeLayout = NODE_LAYOUT_UNIFIED;
        }

        public int getHeaderSize() {
            return HEADER_SIZE;
        }
    }
}
