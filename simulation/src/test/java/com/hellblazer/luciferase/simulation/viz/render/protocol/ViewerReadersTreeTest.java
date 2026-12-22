package com.hellblazer.luciferase.simulation.viz.render.protocol;

import com.hellblazer.luciferase.esvo.core.ESVONodeUnified;
import com.hellblazer.luciferase.esvo.core.ESVOOctreeData;
import com.hellblazer.luciferase.esvo.core.OctreeBuilder;
import com.hellblazer.luciferase.esvt.builder.ESVTBuilder;
import com.hellblazer.luciferase.geometry.Point3i;
import com.hellblazer.luciferase.simulation.viz.render.RegionBuilder;
import com.hellblazer.luciferase.simulation.viz.render.RegionId;
import com.hellblazer.luciferase.simulation.viz.render.SerializationUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The browser viewer's readers of a tree, {@code frame-parser.js} and {@code VoxelRenderer._traverseNode}, run by node on
 * frames built from voxels by {@link OctreeBuilder} and {@link ESVTBuilder} (Luciferase-r8jrw). The script is
 * {@code web-check/check-viewer.mjs}; it needs node and nothing from npm. Without node on the PATH the test is skipped
 * and listed in {@code .github/ci-gated-tests.json}.
 *
 * <p>For an ESVO tree the viewer must draw exactly the input voxels. For an ESVT tree the viewer reads the tetrahedra as
 * octants (it draws boxes), so what is checked is that every node parses to the fields the Java node holds, that the
 * boxes number the leaves of the tree and that they lie in the cube.
 */
class ViewerReadersTreeTest {

    private static final Path WEB = Path.of("src/main/resources/web");
    private static final Path SCRIPT = Path.of("src/test/resources/web-check/check-viewer.mjs");

    static boolean nodeIsAvailable() {
        try {
            var process = new ProcessBuilder("node", "--version").redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return false;
            }
            return process.exitValue() == 0;
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }

    private static List<Point3i> block(int lo, int hi) {
        var voxels = new ArrayList<Point3i>();
        for (int x = lo; x < hi; x++) {
            for (int y = lo; y < hi; y++) {
                for (int z = lo; z < hi; z++) {
                    voxels.add(new Point3i(x, y, z));
                }
            }
        }
        return voxels;
    }

    private static List<Point3i> scatter(int count, int size, long seed) {
        var random = new Random(seed);
        var voxels = new LinkedHashSet<Point3i>();
        while (voxels.size() < count) {
            voxels.add(new Point3i(random.nextInt(size), random.nextInt(size), random.nextInt(size)));
        }
        return new ArrayList<>(voxels);
    }

    private static String array(int count, IntFunction<String> element) {
        var out = new StringBuilder("[");
        for (int i = 0; i < count; i++) {
            out.append(i == 0 ? "" : ",").append(element.apply(i));
        }
        return out.append(']').toString();
    }

    private static String ints(int[] values) {
        return array(values.length, i -> Integer.toString(values[i]));
    }

    private static void writeFrame(Path dir, String name, RegionBuilder.BuildType type, byte[] payload) throws IOException {
        var region = new RegionBuilder.BuiltRegion(new RegionId(0L, 0), 0, type, payload, false, 0L, 0L, 1L);
        var frame = BinaryFrameCodec.encode(region);
        var bytes = new byte[frame.remaining()];
        frame.get(bytes);
        Files.write(dir.resolve(name + ".frame"), bytes);
    }

    private static void esvoCase(Path dir, String name, List<Point3i> voxels, int depth, boolean expectFar) throws IOException {
        try (var builder = new OctreeBuilder(depth)) {
            var data = builder.buildFromVoxels(voxels, depth);
            assertEquals(expectFar, data.getFarPointers().length > 0, name + ": far pointers in the tree");
            writeEsvoCase(dir, name, data, voxels, depth);
        }
    }

    /**
     * A tree whose root points, without the far flag, to a child 16383 nodes on: the largest offset the 14-bit pointer
     * holds (Luciferase-r8jrw). The builder never lays out a tree like that (it places a child just after its parent, or
     * uses a far pointer), so the nodes in between are empty and invalid. One voxel, (0,0,0) of a tree of depth 2, below it.
     */
    private static void esvoEdgeCase(Path dir, String name) throws IOException {
        int far = 16383;
        var data = new ESVOOctreeData(1 << 20);
        for (int i = 0; i <= far; i++) {
            data.setNode(i, new ESVONodeUnified());
        }
        var root = new ESVONodeUnified();
        root.setValid(true);
        root.setChildMask(0b1);
        root.setLeafMask(0);
        root.setChildPtr(far);
        data.setNode(0, root);
        var child = new ESVONodeUnified();
        child.setValid(true);
        child.setChildMask(0b1);
        child.setLeafMask(0b1);
        child.setChildPtr(0);
        data.setNode(far, child);
        data.setMaxDepth(2);
        assertEquals(far, root.getChildPtr(), "the pointer holds 16383");
        assertFalse(root.isFar(), "and is not a far pointer");
        writeEsvoCase(dir, name, data, List.of(new Point3i(0, 0, 0)), 2);
    }

    private static void writeEsvoCase(Path dir, String name, ESVOOctreeData data, List<Point3i> voxels, int depth) throws IOException {
        writeFrame(dir, name, RegionBuilder.BuildType.ESVO, SerializationUtils.serializeESVO(data));
        var indices = data.getNodeIndices();
        var json = new StringBuilder("{\"format\":\"esvo\",\"depth\":").append(depth)
            .append(",\"farPointers\":").append(ints(data.getFarPointers()))
            .append(",\"nodes\":").append(array(indices.length, i -> {
                var node = data.getNode(indices[i]);
                return "[" + node.getChildDescriptor() + "," + node.getContourDescriptor() + "]";
            }))
            .append(",\"voxels\":").append(array(voxels.size(), i -> {
                var v = voxels.get(i);
                return "[" + v.x + "," + v.y + "," + v.z + "]";
            })).append('}');
        Files.writeString(dir.resolve(name + ".json"), json);
    }

    private static void esvtCase(Path dir, String name, List<Point3i> voxels, int depth, int grid) throws IOException {
        var data = new ESVTBuilder().buildFromVoxels(voxels, depth, grid);
        writeFrame(dir, name, RegionBuilder.BuildType.ESVT, SerializationUtils.serializeESVT(data));
        var nodes = data.nodes();
        var json = new StringBuilder("{\"format\":\"esvt\",\"depth\":").append(data.maxDepth())
            .append(",\"leaves\":").append(data.leafCount())
            .append(",\"farPointers\":").append(ints(data.farPointers()))
            .append(",\"nodes\":").append(array(nodes.length, i -> "[" + nodes[i].getChildDescriptor() + "," + nodes[i].getContourDescriptor() + "]"))
            .append('}');
        Files.writeString(dir.resolve(name + ".json"), json);
    }

    @Test
    @EnabledIf(value = "nodeIsAvailable", disabledReason = "node is not on the PATH")
    void theViewerReadsWhatTheBuildersWrite() throws Exception {
        var dir = Files.createTempDirectory("viewer-readers");
        try {
            esvoCase(dir, "esvo-block-d5", block(8, 24), 5, false);
            esvoCase(dir, "esvo-block-d6-far", block(4, 60), 6, true);
            esvoCase(dir, "esvo-scatter-d8", scatter(20000, 256, 5L), 8, true);
            esvoEdgeCase(dir, "esvo-offset-16383");
            esvtCase(dir, "esvt-block-d5", block(8, 24), 5, 32);
            esvtCase(dir, "esvt-scatter-d6", scatter(1500, 64, 7L), 6, 64);

            // Both streams go to files, so a node that fills a pipe or hangs cannot block this test: it waits with a timeout
            var outFile = dir.resolve("node.out").toFile();
            var errFile = dir.resolve("node.err").toFile();
            var process = new ProcessBuilder("node", SCRIPT.toAbsolutePath().toString(), WEB.toAbsolutePath().toString(), dir.toString())
                .redirectOutput(outFile).redirectError(errFile).start();
            boolean finished = process.waitFor(120, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
            }
            var out = Files.readString(outFile.toPath());
            var err = Files.readString(errFile.toPath());
            assertTrue(finished, "the script did not finish in 120 seconds: " + err);
            assertEquals(0, process.exitValue(), "node: " + err);
            var lines = out.lines().filter(l -> l.startsWith("{")).collect(Collectors.toList());
            lines.forEach(l -> System.out.println("VIEWER_READERS " + l));
            assertEquals(6, lines.size(), "one result per case: " + out);
            var bad = lines.stream().filter(l -> !l.contains("\"problems\":[]")).collect(Collectors.toList());
            assertTrue(bad.isEmpty(), String.join("\n", bad));
        } finally {
            try (var files = Files.walk(dir)) {
                files.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }
}
