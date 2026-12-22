/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.esvt.io;

import com.hellblazer.luciferase.esvt.app.ESVTBenchmarkMode;
import com.hellblazer.luciferase.esvt.app.ESVTCommandLine;
import com.hellblazer.luciferase.esvt.app.ESVTInspectMode;
import com.hellblazer.luciferase.esvt.app.ESVTInteractiveMode;
import com.hellblazer.luciferase.esvt.app.ESVTOptimizeMode;
import com.hellblazer.luciferase.esvt.builder.ContourFixtures;
import com.hellblazer.luciferase.esvt.builder.ESVTBuilder;
import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.core.ESVTNodeUnified;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A file of the layout the builder wrote before commit 7a7ff157 (2026-12-20) is refused, not read (Luciferase-r8jrw).
 * That layout has one type-0 root tetrahedron at node 0 and a header root type of 0; the readers draw only the
 * descendants of that tetrahedron, one sixth of the cube. The format has no version stamp that changed with the
 * builder, so the header's root type is what tells the layouts apart: 6 is the cube root, 0 to 5 the old layout. The
 * test reproduces the old layout by hand (a type-0 root with leaf children, as the old builder wrote) and checks
 * every reader entry point: the deserializer, the memory-mapped reader, the stream reader, the compressed
 * deserializer and the four commands that load a file.
 */
class ESVTOldLayoutRefusalTest {

    @TempDir
    Path dir;

    /** The old layout: a type-0 root with one leaf child, rootType 0. */
    private static ESVTData oldLayout() {
        return oldLayout(0);
    }

    /** The old layout of root type {@code type}: a root of that type with one leaf child. */
    private static ESVTData oldLayout(int type) {
        var root = new ESVTNodeUnified((byte) type);
        root.setChildMask(1 << 5);
        root.setLeafMask(1 << 5);
        root.setChildPtr(1);
        var leaf = new ESVTNodeUnified(root.getChildType(5));
        var data = new ESVTData(new ESVTNodeUnified[] {root, leaf}, new int[0], type, 2, 1, 1);
        assertEquals(type, data.rootType());
        assertEquals(type, data.nodes()[0].getTetType());
        return data;
    }

    private static ESVTData cubeRoot() {
        var data = new ESVTBuilder().buildFromVoxels(ContourFixtures.sphere(16, 16, 16, 6f), 4, 32);
        assertEquals(ESVTNodeUnified.CUBE_ROOT_TYPE, data.rootType());
        return data;
    }

    private Path plain(ESVTData data, String name) throws IOException {
        var file = dir.resolve(name);
        try (var ser = new ESVTSerializer()) {
            ser.serialize(data, file);
        }
        return file;
    }

    private Path compressed(ESVTData data, String name) throws IOException {
        var file = dir.resolve(name);
        try (var ser = new ESVTCompressedSerializer()) {
            ser.serialize(data, file);
        }
        return file;
    }

    private Path mapped(ESVTData data, String name) throws IOException {
        var file = dir.resolve(name);
        try (var w = new ESVTMemoryMappedWriter()) {
            w.write(data, file);
        }
        return file;
    }

    private static void assertRefused(IOException e, String what) {
        var m = e.getMessage();
        assertTrue(m.contains("single-root") && m.contains("root type 0") && m.contains("esvt build")
                   && m.contains("7a7ff157"), what + ": the message says what the file is and what to do: " + m);
    }

    @Test
    void everyReaderRefusesTheOldLayoutAndTakesTheCubeRoot() throws Exception {
        var old = oldLayout();
        var oldPlain = plain(old, "old.esvt");
        var oldPacked = compressed(old, "old.esvtz");
        var oldMapped = mapped(old, "old-mapped.esvt");

        try (var des = new ESVTDeserializer()) {
            assertRefused(assertThrows(IOException.class, () -> des.deserialize(oldPlain)), "deserialize");
            assertRefused(assertThrows(IOException.class, () -> des.deserializeWithMetadata(oldPlain)),
                          "deserializeWithMetadata");
        }
        try (var des = new ESVTCompressedDeserializer()) {
            assertRefused(assertThrows(IOException.class, () -> des.deserialize(oldPacked)), "compressed");
        }
        try (var reader = new ESVTMemoryMappedReader()) {
            assertRefused(assertThrows(IOException.class, () -> reader.read(oldMapped)), "mapped read");
            assertRefused(assertThrows(IOException.class, () -> reader.readNode(oldMapped, 0)), "mapped readNode");
            assertRefused(assertThrows(IOException.class, () -> reader.readNodes(oldMapped, 0, 1)),
                          "mapped readNodes");
        }
        assertRefused(assertThrows(IOException.class, () -> new ESVTStreamReader(oldPlain)), "stream reader");

        // the cube root, through the same entry points, loads and is the tree that was written
        var cube = cubeRoot();
        var cubePlain = plain(cube, "cube.esvt");
        var cubePacked = compressed(cube, "cube.esvtz");
        var cubeMapped = mapped(cube, "cube-mapped.esvt");
        try (var des = new ESVTDeserializer()) {
            assertEquals(cube.nodeCount(), des.deserialize(cubePlain).nodeCount());
            assertEquals(cube.nodeCount(), des.deserializeWithMetadata(cubePlain).data().nodeCount());
        }
        try (var des = new ESVTCompressedDeserializer()) {
            assertEquals(cube.nodeCount(), des.deserialize(cubePacked).nodeCount());
        }
        try (var reader = new ESVTMemoryMappedReader()) {
            assertEquals(cube.nodeCount(), reader.read(cubeMapped).nodeCount());
            assertEquals(ESVTNodeUnified.CUBE_ROOT_TYPE, reader.readNode(cubeMapped, 0).getTetType());
            assertEquals(2, reader.readNodes(cubeMapped, 0, 2).length);
        }
        try (var stream = new ESVTStreamReader(cubePlain)) {
            assertEquals(cube.nodeCount(), stream.getTotalNodes());
        }
    }

    /** The old builder wrote a root of the type of the cube's tetrahedron 0, but any of the six types is the old form. */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {0, 1, 2, 3, 4, 5})
    void everyRootTypeBelowTheCubeRootIsRefused(int type) throws Exception {
        var old = oldLayout(type);
        var plain = plain(old, "old-" + type + ".esvt");
        var packed = compressed(old, "old-" + type + ".esvtz");
        var mapped = mapped(old, "old-mapped-" + type + ".esvt");
        var message = "root type " + type;
        try (var des = new ESVTDeserializer()) {
            var e = assertThrows(IOException.class, () -> des.deserialize(plain));
            assertTrue(e.getMessage().contains(message), e.getMessage());
            assertThrows(IOException.class, () -> des.deserializeWithMetadata(plain));
        }
        try (var des = new ESVTCompressedDeserializer()) {
            assertThrows(IOException.class, () -> des.deserialize(packed));
        }
        try (var reader = new ESVTMemoryMappedReader()) {
            assertThrows(IOException.class, () -> reader.read(mapped));
            assertThrows(IOException.class, () -> reader.readNode(mapped, 0));
            assertThrows(IOException.class, () -> reader.readNodes(mapped, 0, 1));
        }
        assertThrows(IOException.class, () -> new ESVTStreamReader(plain));
    }

    @Test
    void anEmptyTreeIsNotAnOldLayout() throws Exception {
        // no nodes: no layout to misread, whatever root type the header holds
        var empty = new ESVTData(new ESVTNodeUnified[0], 0, 0, 0, 0);
        var file = plain(empty, "empty.esvt");
        try (var des = new ESVTDeserializer()) {
            assertEquals(0, des.deserialize(file).nodeCount());
        }
    }

    @Test
    void aCorruptHeaderIsRefusedWhateverItsRootType() throws Exception {
        var cube = plain(cubeRoot(), "cube.esvt");
        // root type 9 is no root type
        var bytes = Files.readAllBytes(cube);
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(20, 9);
        var badType = dir.resolve("bad-type.esvt");
        Files.write(badType, bytes);
        try (var des = new ESVTDeserializer()) {
            var e = assertThrows(IOException.class, () -> des.deserialize(badType));
            assertTrue(e.getMessage().contains("root type 9"), e.getMessage());
        }
        // the header says cube root and node 0 is a type-0 tetrahedron
        var mismatch = plain(new ESVTData(oldLayout().nodes(), new int[0], new int[0], ESVTNodeUnified.CUBE_ROOT_TYPE,
                                          1, 1, 1, 0, new int[0]), "mismatch.esvt");
        try (var des = new ESVTDeserializer()) {
            var e = assertThrows(IOException.class, () -> des.deserialize(mismatch));
            assertTrue(e.getMessage().contains("node 0 has type 0"), e.getMessage());
        }
        // a truncated header, a truncated node array and a bad magic number
        var cutHeader = dir.resolve("cut-header.esvt");
        Files.write(cutHeader, java.util.Arrays.copyOf(Files.readAllBytes(cube), 10));
        var cutNodes = dir.resolve("cut-nodes.esvt");
        Files.write(cutNodes, java.util.Arrays.copyOf(Files.readAllBytes(cube), 70));
        var badMagic = dir.resolve("bad-magic.esvt");
        var magic = Files.readAllBytes(cube);
        magic[0] ^= 0x55;
        Files.write(badMagic, magic);
        try (var des = new ESVTDeserializer()) {
            for (var f : new Path[] {cutHeader, cutNodes, badMagic}) {
                assertThrows(IOException.class, () -> des.deserialize(f), f.getFileName().toString());
            }
        }
        assertThrows(IOException.class, () -> new ESVTStreamReader(badMagic));
    }

    @Test
    void theCommandsThatLoadAFileRefuseTheOldLayoutWithTheMessage() throws Exception {
        var old = plain(oldLayout(), "old.esvt");
        for (var mode : new String[] {"inspect", "optimize", "benchmark", "interactive"}) {
            var text = new StringBuilder();
            int exit = runMode(mode, old, text);
            assertNotEquals(0, exit, mode + " exit code on the old layout: " + text);
            assertTrue(text.toString().contains("single-root") && text.toString().contains("esvt build"),
                       mode + " says what the file is and what to do: " + text);
        }
        // the cube root still goes through the commands that need no display
        var cube = plain(cubeRoot(), "cube.esvt");
        for (var mode : new String[] {"inspect", "optimize"}) {
            var text = new StringBuilder();
            assertEquals(0, runMode(mode, cube, text), mode + " on the cube root: " + text);
            assertFalse(text.toString().contains("single-root"), text.toString());
        }
    }

    private int runMode(String mode, Path file, StringBuilder text) {
        var config = new ESVTCommandLine.Config();
        config.inputFile = file.toString();
        config.outputFile = dir.resolve(mode + "-" + file.getFileName() + ".out.esvt").toString();
        config.warmupIterations = 1;
        config.benchmarkIterations = 1;
        config.numRays = 10;
        var bytes = new ByteArrayOutputStream();
        var out = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        int exit = switch (mode) {
            case "inspect" -> new ESVTInspectMode(config, out).execute();
            case "optimize" -> new ESVTOptimizeMode(config, out).execute();
            case "benchmark" -> new ESVTBenchmarkMode(config, out).execute();
            default -> new ESVTInteractiveMode(config, out).execute();
        };
        text.append(bytes.toString(StandardCharsets.UTF_8));
        return exit;
    }
}
