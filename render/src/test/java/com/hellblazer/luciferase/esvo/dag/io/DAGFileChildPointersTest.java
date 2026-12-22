package com.hellblazer.luciferase.esvo.dag.io;

import com.hellblazer.luciferase.esvo.core.ESVOOctreeData;
import com.hellblazer.luciferase.esvo.core.OctreeBuilder;
import com.hellblazer.luciferase.esvo.dag.DAGBuilder;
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
    static Set<Point3i> decode(DAGOctreeData dag) {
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
    void aLoadedDagWhoseWrittenOneNeededAFarPointerResolvesEveryChildAsItDid() throws IOException {
        var voxels = scattered(8000, 10, 3);
        var written = DAGBuilder.from(tree(voxels, 10)).build();
        var file = dir.resolve("scattered.dag");
        DAGSerializer.serialize(written, file);
        var loaded = DAGDeserializer.deserialize(file);
        assertTrue(written.getFarPointers().length > 100, "far entries: " + written.getFarPointers().length);
        assertArrayEquals(written.getChildPointers(), loaded.getChildPointers(), "the child-pointer table");
        assertArrayEquals(written.getFarPointers(), loaded.getFarPointers(), "the far table");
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

    @Test
    void aFileWithAFarIndexTheFarTableLacksIsRefused() throws IOException {
        var dag = DAGBuilder.from(tree(scattered(8000, 10, 3), 10)).build();
        int far = -1;
        for (int i = 0; i < dag.nodeCount() && far < 0; i++) {
            far = dag.getNode(i).isFar() ? i : -1;
        }
        assertTrue(far >= 0, "a far node");
        var bytes = bytesOf(dag, dir.resolve("ok.dag"));
        int at = 32 + far * 8;
        int descriptor = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt(at);
        putInt(bytes, at, (descriptor & ~(0x3FFF << 17)) | (16383 << 17));
        var e = refused(bytes, dir.resolve("far.dag"));
        assertTrue(e.getMessage().contains("far index 16383") && e.getMessage().contains("far table has " + dag.getFarPointers().length), e.getMessage());
    }

    @Test
    void aTruncatedFileIsRefusedWhereverItEnds() throws IOException {
        var dag = DAGBuilder.from(tree(ContourFixtures.block(8, 24, 8, 24, 8, 24), 5)).build();
        var bytes = bytesOf(dag, dir.resolve("ok.dag"));
        for (int length : new int[] { 40, 32 + dag.nodeCount() * 8 + 2, 32 + dag.nodeCount() * 8 + 10, bytes.length - 3 }) {
            refused(java.util.Arrays.copyOf(bytes, length), dir.resolve("cut-" + length + ".dag"));
        }
    }

    @Test
    void theWriterRefusesADagWhoseFarIndexTheFarTableLacks() throws IOException {
        var dag = DAGBuilder.from(tree(scattered(8000, 10, 3), 10)).build();
        var broken = new DAGOctreeDataImpl(dag.nodes(), dag.getChildPointers(), new int[0], dag.getMetadata());
        var e = assertThrows(IllegalArgumentException.class, () -> DAGSerializer.serialize(broken, dir.resolve("broken.dag")));
        assertTrue(e.getMessage().contains("far flag") && e.getMessage().contains("far table has 0"), e.getMessage());
    }
}
