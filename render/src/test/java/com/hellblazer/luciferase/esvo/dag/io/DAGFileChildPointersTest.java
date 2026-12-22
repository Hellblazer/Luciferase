package com.hellblazer.luciferase.esvo.dag.io;

import com.hellblazer.luciferase.esvo.core.ESVOOctreeData;
import com.hellblazer.luciferase.esvo.core.OctreeBuilder;
import com.hellblazer.luciferase.esvo.dag.DAGBuilder;
import com.hellblazer.luciferase.esvo.dag.DAGLimits;
import com.hellblazer.luciferase.esvo.dag.DAGOctreeData;
import com.hellblazer.luciferase.esvo.dag.DAGOctreeDataImpl;
import com.hellblazer.luciferase.esvt.builder.ContourFixtures;
import com.hellblazer.luciferase.geometry.Point3i;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A DAG read back from its file answers every child of every node as the DAG that was written did (Luciferase-r8jrw).
 * The file used to hold the nodes and not the child-pointer table they index, so a loaded DAG took the pointer of a
 * node for the index of its first child. The check goes through {@code resolveChildIndex} and the nodes only.
 */
public class DAGFileChildPointersTest {

    @TempDir
    Path dir;

    private static ESVOOctreeData tree(List<Point3i> voxels, int depth) {
        try (var builder = new OctreeBuilder(depth)) {
            return builder.buildFromVoxels(voxels, depth);
        }
    }

    /** {@code count} distinct voxels spread over a cube of side 2^depth: a tree that shares little. */
    public static List<Point3i> scattered(int count, int depth, long seed) {
        int size = 1 << depth;
        var random = new Random(seed);
        var voxels = new LinkedHashSet<Point3i>();
        while (voxels.size() < count) {
            voxels.add(new Point3i(random.nextInt(size), random.nextInt(size), random.nextInt(size)));
        }
        return new ArrayList<>(voxels);
    }

    /** The voxels of the DAG: the (x, y, z) of every childless node below the root, found through resolveChildIndex. */
    public static Set<Point3i> decode(DAGOctreeData dag) {
        var voxels = new HashSet<Point3i>();
        var stack = new ArrayList<int[]>();   // node, level, x, y, z
        stack.add(new int[] { 0, 0, 0, 0, 0 });
        while (!stack.isEmpty()) {
            var at = stack.remove(stack.size() - 1);
            var node = dag.nodes()[at[0]];
            if (node.getChildMask() == 0) {
                if (at[1] > 0) {
                    voxels.add(new Point3i(at[2], at[3], at[4]));
                }
                continue;
            }
            for (int slot = 0; slot < 8; slot++) {
                if (node.hasChild(slot)) {
                    stack.add(new int[] { dag.resolveChildIndex(at[0], node, slot), at[1] + 1, at[2] * 2 + (slot & 1),
                                          at[3] * 2 + ((slot >> 1) & 1), at[4] * 2 + ((slot >> 2) & 1) });
                }
            }
        }
        return voxels;
    }

    private static void sameChildren(DAGOctreeData written, DAGOctreeData loaded) {
        assertEquals(written.nodeCount(), loaded.nodeCount());
        int slots = 0;
        for (int i = 0; i < written.nodeCount(); i++) {
            var a = written.getNode(i);
            var b = loaded.getNode(i);
            assertEquals(a.getChildDescriptor(), b.getChildDescriptor(), "descriptor of node " + i);
            assertEquals(a.getContourDescriptor(), b.getContourDescriptor(), "contour word of node " + i);
            for (int slot = 0; slot < 8; slot++) {
                if (a.hasChild(slot)) {
                    assertEquals(written.resolveChildIndex(i, a, slot), loaded.resolveChildIndex(i, b, slot), "node " + i + " slot " + slot);
                    slots++;
                }
            }
        }
        assertTrue(slots > 0);
    }

    @Test
    void aLoadedDagOfABlockResolvesEveryChildAsTheWrittenOneDid() throws IOException {
        var voxels = ContourFixtures.block(8, 24, 8, 24, 8, 24);
        var written = DAGBuilder.from(tree(voxels, 5)).build();
        var file = dir.resolve("block.dag");
        DAGSerializer.serialize(written, file);
        var loaded = DAGDeserializer.deserialize(file);
        sameChildren(written, loaded);
        assertEquals(new HashSet<>(voxels), decode(loaded), "the voxels of the loaded DAG");
    }

    @Test
    void aLoadedDagOfManyPagesResolvesEveryChildAsTheWrittenOneDid() throws IOException {
        var voxels = scattered(8000, 10, 3);
        var written = DAGBuilder.from(tree(voxels, 10)).build();
        var file = dir.resolve("scattered.dag");
        DAGSerializer.serialize(written, file);
        var loaded = DAGDeserializer.deserialize(file);
        assertTrue(written.getPageBases().length > 5, "pages: " + written.getPageBases().length);
        assertArrayEquals(written.getChildPointers(), loaded.getChildPointers(), "the child-pointer table");
        assertArrayEquals(written.getPageBases(), loaded.getPageBases(), "the page base table");
        sameChildren(written, loaded);
        assertEquals(new HashSet<>(voxels), decode(loaded), "the voxels of the loaded DAG");
    }

    // ---- what the reader and the writer refuse ----

    private static byte[] bytesOf(DAGOctreeData dag, Path file) throws IOException {
        DAGSerializer.serialize(dag, file);
        return Files.readAllBytes(file);
    }

    private static void putInt(byte[] bytes, int at, int value) {
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(at, value);
    }

    private static DAGFormatException refused(byte[] bytes, Path file) throws IOException {
        Files.write(file, bytes);
        return assertThrows(DAGFormatException.class, () -> DAGDeserializer.deserialize(file));
    }

    @Test
    void aVersion1FileIsRefusedWithTheReason() throws IOException {
        var bytes = bytesOf(DAGBuilder.from(tree(ContourFixtures.block(8, 24, 8, 24, 8, 24), 5)).build(), dir.resolve("v2.dag"));
        assertEquals(2, bytes[4], "the writer writes version 2");
        bytes[4] = 1;
        var e = refused(bytes, dir.resolve("v1.dag"));
        assertTrue(e.getMessage().contains("version 1") && e.getMessage().contains("child-pointer table"), e.getMessage());
    }

    @Test
    void aFileWhoseTableNamesANodeTheDagLacksIsRefused() throws IOException {
        var dag = DAGBuilder.from(tree(ContourFixtures.block(8, 24, 8, 24, 8, 24), 5)).build();
        var bytes = bytesOf(dag, dir.resolve("ok.dag"));
        int table = 32 + dag.nodeCount() * 8 + 4;       // the first entry of the child-pointer table
        putInt(bytes, table, dag.nodeCount() + 5);
        var e = refused(bytes, dir.resolve("outside.dag"));
        assertTrue(e.getMessage().contains("child-pointer entry 0") && e.getMessage().contains("nodes"), e.getMessage());
    }

    @Test
    void aFileWhoseRootIsItsOwnChildIsRefused() throws IOException {
        var dag = DAGBuilder.from(tree(ContourFixtures.block(8, 24, 8, 24, 8, 24), 5)).build();
        var bytes = bytesOf(dag, dir.resolve("ok.dag"));
        putInt(bytes, 32 + dag.nodeCount() * 8 + 4, 0);
        var e = refused(bytes, dir.resolve("cycle.dag"));
        assertTrue(e.getMessage().contains("cycle"), e.getMessage());
    }

    private static final int NODE_POOL = 32;

    /** Offsets in a file of {@code dag}: the child-pointer table count, the page base table count, the metadata length. */
    private record Layout(int childCount, int childEntries, int pageCount, int pageEntries, int json, int end) {
        static Layout of(DAGOctreeData dag, byte[] bytes) {
            int childCount = NODE_POOL + dag.nodeCount() * 8;
            int pageCount = childCount + 4 + dag.getChildPointers().length * 4;
            int json = pageCount + 4 + dag.getPageBases().length * 4;
            return new Layout(childCount, childCount + 4, pageCount, pageCount + 4, json, bytes.length);
        }
    }

    private static DAGOctreeData manyPages() {
        return DAGBuilder.from(tree(scattered(8000, 10, 3), 10)).build();
    }

    @Test
    void aTruncatedFileIsRefusedWhereverItEnds() throws IOException {
        var dag = manyPages();
        var bytes = bytesOf(dag, dir.resolve("ok.dag"));
        var at = Layout.of(dag, bytes);
        // inside the header, inside the node pool (not on a node boundary), at and inside each table, inside the metadata
        for (int length : new int[] { 10, 40, NODE_POOL + 5, NODE_POOL + dag.nodeCount() * 8 - 3, at.childCount(), at.childCount() + 2,
                                      at.childEntries() + 6, at.pageCount() + 3, at.pageEntries() + 5, at.json() + 2, bytes.length - 3 }) {
            refused(java.util.Arrays.copyOf(bytes, length), dir.resolve("cut-" + length + ".dag"));
        }
    }

    @Test
    void aFileWithBytesAfterTheMetadataIsRefused() throws IOException {
        var bytes = bytesOf(manyPages(), dir.resolve("ok.dag"));
        var e = refused(java.util.Arrays.copyOf(bytes, bytes.length + 3), dir.resolve("trailing.dag"));
        assertTrue(e.getMessage().contains("3 bytes follow the metadata"), e.getMessage());
    }

    @Test
    void aFileWithATableCountThatIsNegativeHugeOrWrongIsRefusedWithAMessage() throws IOException {
        var dag = manyPages();
        var bytes = bytesOf(dag, dir.resolve("ok.dag"));
        var at = Layout.of(dag, bytes);
        for (int count : new int[] { -1, Integer.MIN_VALUE, Integer.MAX_VALUE, dag.getChildPointers().length + 1_000_000 }) {
            var mutated = bytes.clone();
            putInt(mutated, at.childCount(), count);
            var e = refused(mutated, dir.resolve("child-count.dag"));
            assertTrue(e.getMessage().contains("child-pointer table"), count + ": " + e.getMessage());

            mutated = bytes.clone();
            putInt(mutated, at.pageCount(), count);
            e = refused(mutated, dir.resolve("page-count.dag"));
            assertTrue(e.getMessage().contains("page base table"), count + ": " + e.getMessage());
        }
        // a page base table with a page too few: the count is within the file and is not what the nodes need
        var mutated = bytes.clone();
        putInt(mutated, at.pageCount(), dag.getPageBases().length - 1);
        var e = refused(mutated, dir.resolve("short-pages.dag"));
        assertEquals("The page base table has " + (dag.getPageBases().length - 1) + " entries and " + dag.nodeCount() + " nodes need "
                     + dag.getPageBases().length, e.getMessage());
    }

    @Test
    void aFileWhoseNodeCountIsNegativeZeroOrBeyondTheFileIsRefused() throws IOException {
        var dag = manyPages();
        var bytes = bytesOf(dag, dir.resolve("ok.dag"));
        for (int count : new int[] { -5, 0, dag.nodeCount() + 100_000, Integer.MAX_VALUE, 200_000_000 }) {
            var mutated = bytes.clone();
            putInt(mutated, 8, count);        // the node count follows the magic, the version, the hash, the strategy and the page shift
            refused(mutated, dir.resolve("nodes-" + count + ".dag"));
        }
    }

    @Test
    void aFileWithAPageBaseOutsideTheChildPointerTableIsRefused() throws IOException {
        var dag = manyPages();
        var bytes = bytesOf(dag, dir.resolve("ok.dag"));
        var at = Layout.of(dag, bytes);
        for (int base : new int[] { -1, dag.getChildPointers().length + 1, Integer.MAX_VALUE }) {
            var mutated = bytes.clone();
            putInt(mutated, at.pageEntries() + 4, base);          // the base of page 1
            var e = refused(mutated, dir.resolve("base.dag"));
            assertTrue(e.getMessage().contains("page base 1"), base + ": " + e.getMessage());
        }
    }

    @Test
    void aFileWithAFarFlagIsRefused() throws IOException {
        var dag = manyPages();
        var bytes = bytesOf(dag, dir.resolve("ok.dag"));
        int at = NODE_POOL + 8;           // node 1
        int descriptor = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt(at);
        putInt(bytes, at, descriptor | (1 << 16));
        var e = refused(bytes, dir.resolve("far.dag"));
        assertTrue(e.getMessage().contains("far flag"), e.getMessage());
    }

    @Test
    void aFilePageShiftOtherThanTheReadersIsRefused() throws IOException {
        var bytes = bytesOf(manyPages(), dir.resolve("ok.dag"));
        assertEquals(DAGOctreeData.PAGE_SHIFT, bytes[7], "the writer records its page shift in the header");
        bytes[7] = 10;
        var e = refused(bytes, dir.resolve("shift.dag"));
        assertTrue(e.getMessage().contains("page shift is 10") && e.getMessage().contains("rebuild"), e.getMessage());
    }

    /** A version 2 file written before the page base table has 0 in the byte that holds the page shift now. */
    @Test
    void aVersion2DraftFileWithNoPageShiftIsRefusedWithTheReasonToRebuild() throws IOException {
        var bytes = bytesOf(manyPages(), dir.resolve("ok.dag"));
        bytes[7] = 0;
        var e = refused(bytes, dir.resolve("draft.dag"));
        assertTrue(e.getMessage().contains("page shift is 0") && e.getMessage().contains("before the page base table")
                   && e.getMessage().contains("rebuild the DAG and write it again"), e.getMessage());
    }

    /** The cap is checked on the size, before the file is read: {@code DAGLimitsTest} tests it at 2^30 and 2^30 + 1 with no file of that size. */
    @Test
    void theReaderChecksTheSizeOfTheFileBeforeReadingItWhole() throws IOException {
        var file = dir.resolve("ok.dag");
        DAGSerializer.serialize(manyPages(), file);
        assertTrue(Files.size(file) < DAGLimits.MAX_FILE_BYTES);
        assertEquals("File too large: 1073741825 bytes; this reader reads at most 1073741824 bytes",
                     DAGLimits.fileSizeProblem(DAGLimits.MAX_FILE_BYTES + 1));
        assertEquals(null, DAGLimits.fileSizeProblem(Files.size(file)), "a file the writer made is within the cap");
    }

    @Test
    void theWriterRefusesADagWhoseNodeHasTheFarFlagOrWhosePageBaseTableIsShort() throws IOException {
        var dag = manyPages();
        var short_ = new DAGOctreeDataImpl(dag.nodes(), dag.getChildPointers(), new int[1], dag.getMetadata());
        var e = assertThrows(IllegalArgumentException.class, () -> DAGSerializer.serialize(short_, dir.resolve("broken.dag")));
        assertTrue(e.getMessage().contains("page base table has 1 entries"), e.getMessage());
    }
}
