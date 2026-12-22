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
package com.hellblazer.luciferase.render.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import com.hellblazer.luciferase.geometry.Point3i;

/**
 * Each reader on valid files and on each way a file can be malformed. A refusal names the file and an offset (or, for
 * a header problem, says what is wrong), and is a {@link ModelFormatException}: never an index error and never an
 * out-of-memory error.
 */
@Timeout(60)
class ModelReadersTest {

    @TempDir
    Path dir;

    private static Set<Point3i> set(List<Point3i> l) {
        return new HashSet<>(l);
    }

    private Path write(String name, byte[] b) throws IOException {
        var f = dir.resolve(name);
        Files.write(f, b);
        return f;
    }

    private Path write(String name, String s) throws IOException {
        return write(name, s.getBytes(StandardCharsets.ISO_8859_1));
    }

    /** The reader refuses the file, and the message names the file and holds every fragment. */
    private static void refused(ModelFormatException e, Path f, String... fragments) {
        assertTrue(e.getMessage().contains(f.toString()), "message names the file: " + e.getMessage());
        for (var frag : fragments) {
            assertTrue(e.getMessage().contains(frag), "message holds '" + frag + "': " + e.getMessage());
        }
    }

    // ---------------------------------------------------------------- binvox

    @Test
    void binvoxReadsRunsInXZYOrder() throws IOException {
        var voxels = Set.of(new Point3i(0, 0, 0), new Point3i(1, 2, 3), new Point3i(3, 3, 3), new Point3i(2, 0, 1));
        for (int version = 1; version <= 2; version++) {
            var f = write("m" + version + ".binvox", ModelFixtures.binvox(4, version, voxels));
            var m = BinvoxReader.read(f);
            assertEquals(voxels, set(m.voxels()), "version " + version);
            assertEquals(4, m.grid());
        }
    }

    @Test
    void binvoxIndexIsXThenZThenYFastest() throws IOException {
        // d = 4: index = x*16 + z*4 + y. Voxel at index 0 is (0,0,0); index 27 = 1*16 + 2*4 + 3 is x=1, z=2, y=3.
        var out = new java.io.ByteArrayOutputStream();
        out.writeBytes("#binvox 1\ndim 4 4 4\ndata\n".getBytes(StandardCharsets.US_ASCII));
        out.write(1);
        out.write(1); // index 0
        out.write(0);
        out.write(26); // indices 1..26
        out.write(1);
        out.write(1); // index 27
        out.write(0);
        out.write(36); // indices 28..63
        var m = BinvoxReader.read(write("idx.binvox", out.toByteArray()));
        assertEquals(Set.of(new Point3i(0, 0, 0), new Point3i(1, 3, 2)), set(m.voxels()));
        assertEquals(2, m.extentX());
        assertEquals(4, m.extentY());
        assertEquals(3, m.extentZ());
    }

    private String binvoxHeader(String line1, String dim) {
        return line1 + "\n" + dim + "\ndata\n";
    }

    @Test
    void binvoxRefusesEachMalformedCase() throws IOException {
        var ok = binvoxHeader("#binvox 1", "dim 2 2 2");
        // 8 voxels in one run of 8, then nothing
        byte[] eight = {1, 8};
        var cases = new java.util.LinkedHashMap<String, byte[]>();
        cases.put("magic", ("#notbinvox 1\ndim 2 2 2\ndata\n").getBytes());
        cases.put("version", binvoxHeader("#binvox 3", "dim 2 2 2").getBytes());
        cases.put("unequal", binvoxHeader("#binvox 1", "dim 2 2 3").getBytes());
        cases.put("zero", binvoxHeader("#binvox 1", "dim 0 0 0").getBytes());
        cases.put("huge", binvoxHeader("#binvox 1", "dim 4097 4097 4097").getBytes());
        cases.put("notint", binvoxHeader("#binvox 1", "dim a b c").getBytes());
        cases.put("nodim", "#binvox 1\ndata\n".getBytes());
        cases.put("nodata", "#binvox 1\ndim 2 2 2\n".getBytes());
        cases.put("badtranslate", "#binvox 1\ndim 2 2 2\ntranslate 0 x 0\ndata\n".getBytes());
        cases.put("unknownline", "#binvox 1\ndim 2 2 2\nfoo 1\ndata\n".getBytes());
        cases.put("empty", new byte[0]);
        for (var e : cases.entrySet()) {
            var f = write(e.getKey() + ".binvox", e.getValue());
            var ex = assertThrows(ModelFormatException.class, () -> BinvoxReader.read(f), e.getKey());
            refused(ex, f);
        }
        // data cases share a good header
        var count0 = write("count0.binvox", concat(ok.getBytes(), new byte[] {1, 0, 0, 8}));
        refused(assertThrows(ModelFormatException.class, () -> BinvoxReader.read(count0)), count0, "count 0", "offset");
        var overflow = write("overflow.binvox", concat(ok.getBytes(), new byte[] {0, (byte) 200}));
        refused(assertThrows(ModelFormatException.class, () -> BinvoxReader.read(overflow)), overflow, "overflows",
                "offset");
        var shortRun = write("short.binvox", concat(ok.getBytes(), new byte[] {1, 5}));
        refused(assertThrows(ModelFormatException.class, () -> BinvoxReader.read(shortRun)), shortRun, "truncated",
                "offset");
        var oddByte = write("oddbyte.binvox", concat(ok.getBytes(), new byte[] {1, 4, 1}));
        refused(assertThrows(ModelFormatException.class, () -> BinvoxReader.read(oddByte)), oddByte, "truncated",
                "offset");
        var trailing = write("trailing.binvox", concat(ok.getBytes(), concat(eight, new byte[] {7})));
        refused(assertThrows(ModelFormatException.class, () -> BinvoxReader.read(trailing)), trailing,
                "after the last run");
    }

    @Test
    void binvoxStopsAtTheVoxelCapWithoutBuildingTheGrid() throws IOException {
        // dim 4096 declared, all set: 2^36 voxels in 270 million runs would be 540 MB; use dim 200 (8M voxels)
        var out = new java.io.ByteArrayOutputStream();
        out.writeBytes("#binvox 1\ndim 200 200 200\ndata\n".getBytes(StandardCharsets.US_ASCII));
        long total = 200L * 200 * 200;
        for (long i = 0; i < total / 255 + 1; i++) {
            out.write(1);
            out.write((int) Math.min(255, total - i * 255));
        }
        var f = write("full.binvox", out.toByteArray());
        refused(assertThrows(ModelFormatException.class, () -> BinvoxReader.read(f)), f, "too many set voxels");
    }

    // ---------------------------------------------------------------- vox

    @Test
    void voxReadsOneModel() throws IOException {
        var f = new ModelFixtures.Vox(150).model(4, 4, 4, new int[] {0, 0, 0}, new int[] {3, 2, 1})
                                          .write(dir.resolve("one.vox"));
        var m = VoxReader.read(f);
        assertEquals(Set.of(new Point3i(0, 0, 0), new Point3i(3, 2, 1)), set(m.voxels()));
        assertEquals(4, m.grid());
    }

    @Test
    void voxWithoutASceneGraphUnionsTheModelsAtTheirStoredCoordinates() throws IOException {
        var f = new ModelFixtures.Vox(150).model(4, 4, 4, new int[] {0, 0, 0})
                                          .model(8, 8, 8, new int[] {5, 6, 7})
                                          .write(dir.resolve("two.vox"));
        var m = VoxReader.read(f);
        assertEquals(Set.of(new Point3i(0, 0, 0), new Point3i(5, 6, 7)), set(m.voxels()));
    }

    @Test
    void voxPlacesShapesByTheSceneGraph() throws IOException {
        // model 0: size 4, voxels (2,1,1) and (3,1,1); pivot = floor(4/2) = 2 so local (0,-1,-1) and (1,-1,-1)
        // instance 1: translation (10,0,0)                    -> (10,-1,-1) (11,-1,-1)
        // instance 2: _r 105 = rows (0,1,0) (0,0,-1) (-1,0,0), so R*(x,y,z) = (y,-z,-x), then t (0,20,0)
        //             (0,-1,-1) -> (-1,1,0)+t = (-1,21,0);  (1,-1,-1) -> (-1,1,-1)+t = (-1,21,-1)
        // a hidden transform and one on a hidden layer place nothing
        var f = new ModelFixtures.Vox(200).model(4, 4, 4, new int[] {2, 1, 1}, new int[] {3, 1, 1})
                                          .transform(0, 1, -1, false, null, null)
                                          .group(1, 2, 4, 6, 8)
                                          .transform(2, 3, 0, false, null, "10 0 0")
                                          .shape(3, 0)
                                          .transform(4, 5, 0, false, "105", "0 20 0")
                                          .shape(5, 0)
                                          .transform(6, 7, 0, true, null, "50 50 50")
                                          .shape(7, 0)
                                          .transform(8, 9, 3, false, null, "-50 -50 -50")
                                          .shape(9, 0)
                                          .layer(3, true)
                                          .write(dir.resolve("graph.vox"));
        var m = VoxReader.read(f);
        // shift by the minimum (-1, -1, -1)
        var expected = Set.of(new Point3i(11, 0, 0), new Point3i(12, 0, 0), new Point3i(0, 22, 1),
                              new Point3i(0, 22, 0));
        assertEquals(expected, set(m.voxels()));
    }

    private byte[] voxWith(java.util.function.Consumer<ModelFixtures.Vox> c) {
        var v = new ModelFixtures.Vox(200);
        c.accept(v);
        return v.bytes();
    }

    @Test
    void voxRefusesEachMalformedCase() throws IOException {
        var good = new ModelFixtures.Vox(150).model(4, 4, 4, new int[] {1, 1, 1}).bytes();
        var cases = new java.util.LinkedHashMap<String, byte[]>();
        var badMagic = good.clone();
        badMagic[0] = 'X';
        cases.put("magic", badMagic);
        cases.put("version", new ModelFixtures.Vox(100).model(2, 2, 2, new int[] {0, 0, 0}).bytes());
        cases.put("truncatedHeader", java.util.Arrays.copyOf(good, 6));
        cases.put("truncatedChunk", java.util.Arrays.copyOf(good, good.length - 3));
        var notMain = good.clone();
        notMain[8] = 'Z';
        cases.put("notmain", notMain);
        cases.put("xyziWithoutSize", voxWith(v -> v.chunk("XYZI", ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                                                                         .putInt(1).put(new byte[] {0, 0, 0, 1}).array())));
        cases.put("voxelOutside", new ModelFixtures.Vox(150).model(2, 2, 2, new int[] {5, 0, 0}).bytes());
        cases.put("countMismatch", voxWith(v -> {
            v.chunk("SIZE", ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putInt(2).putInt(2).putInt(2).array());
            v.chunk("XYZI", ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(9).put(new byte[] {0, 0, 0, 1})
                                      .array());
        }));
        cases.put("sizeZero", voxWith(v -> v.chunk("SIZE", ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                                                                    .putInt(0).putInt(2).putInt(2).array())));
        cases.put("cycle", new ModelFixtures.Vox(200).model(2, 2, 2, new int[] {0, 0, 0})
                                                     .transform(0, 1, -1, false, null, null)
                                                     .group(1, 0).bytes());
        cases.put("missingChild", new ModelFixtures.Vox(200).model(2, 2, 2, new int[] {0, 0, 0})
                                                           .transform(0, 7, -1, false, null, null).bytes());
        cases.put("missingModel", new ModelFixtures.Vox(200).model(2, 2, 2, new int[] {0, 0, 0})
                                                           .transform(0, 1, -1, false, null, null).shape(1, 5).bytes());
        cases.put("twoRoots", new ModelFixtures.Vox(200).model(2, 2, 2, new int[] {0, 0, 0})
                                                       .shape(1, 0).shape(2, 0).bytes());
        cases.put("badRotation", new ModelFixtures.Vox(200).model(2, 2, 2, new int[] {0, 0, 0})
                                                           .transform(0, 1, -1, false, "5", "0 0 0").shape(1, 0)
                                                           .bytes());
        cases.put("badTranslation", new ModelFixtures.Vox(200).model(2, 2, 2, new int[] {0, 0, 0})
                                                              .transform(0, 1, -1, false, null, "1 2").shape(1, 0)
                                                              .bytes());
        for (var e : cases.entrySet()) {
            var f = write(e.getKey() + ".vox", e.getValue());
            var ex = assertThrows(ModelFormatException.class, () -> VoxReader.read(f), e.getKey());
            refused(ex, f);
            if (!e.getKey().equals("twoRoots") && !e.getKey().equals("missingChild")) {
                assertTrue(ex.offset() >= 0, e.getKey() + " gives an offset: " + ex.getMessage());
            }
        }
    }

    @Test
    void voxRefusesAChunkLongerThanTheFile() throws IOException {
        var good = new ModelFixtures.Vox(150).model(2, 2, 2, new int[] {0, 0, 0}).bytes();
        var bad = good.clone();
        // the SIZE chunk's content length sits at 20 + 4 .. : MAIN header is 8..19, then 'SIZE', n at 24
        ByteBuffer.wrap(bad).order(ByteOrder.LITTLE_ENDIAN).putInt(24, 1_000_000);
        var f = write("long.vox", bad);
        refused(assertThrows(ModelFormatException.class, () -> VoxReader.read(f)), f, "runs past", "offset 20");
    }

    // ---------------------------------------------------------------- obj

    @Test
    void objReadsPolygonsRelativeIndicesAndIgnoresTheRest() throws IOException {
        var f = write("a.obj", "# comment\nmtllib x.mtl\no thing\nv 0 0 0\nv 1 0 0\nv 1 1 0 1.0\nv 0 1 0\nvt 0 0\nvn 0 0 1\n"
                               + "usemtl m\ns off\nf 1/1/1 2/2/1 3/3/1 4//1\nv 0 0 1\nf -1 -4 -3\nf 1 2 \\\n 3\n"
                               + "l 1 2\np 1\n");
        var m = ObjReader.read(f);
        assertEquals(5, m.vertexCount());
        assertEquals(4, m.triangleCount()); // quad -> 2, triangle, continued triangle
        assertEquals(0, m.index(0, 0));
        assertEquals(1, m.index(0, 1));
        assertEquals(2, m.index(0, 2));
        assertEquals(0, m.index(1, 0));
        assertEquals(2, m.index(1, 1));
        assertEquals(3, m.index(1, 2));
        // f -1 -4 -3 with 5 vertices defined: 4, 1, 2 (zero based)
        assertEquals(4, m.index(2, 0));
        assertEquals(1, m.index(2, 1));
        assertEquals(2, m.index(2, 2));
        assertEquals(2, m.index(3, 2));
    }

    @Test
    void objRefusesEachMalformedCase() throws IOException {
        var cases = new java.util.LinkedHashMap<String, String>();
        cases.put("index0", "v 0 0 0\nv 1 0 0\nv 0 1 0\nf 0 1 2\n");
        cases.put("tooHigh", "v 0 0 0\nv 1 0 0\nv 0 1 0\nf 1 2 4\n");
        cases.put("tooLow", "v 0 0 0\nv 1 0 0\nv 0 1 0\nf 1 2 -4\n");
        cases.put("twoVertices", "v 0 0 0\nv 1 0 0\nf 1 2\n");
        cases.put("notNumber", "v 0 0 0\nv 1 x 0\nv 0 1 0\nf 1 2 3\n");
        cases.put("tooFewCoords", "v 0 0\n");
        cases.put("notInt", "v 0 0 0\nv 1 0 0\nv 0 1 0\nf 1 2 q\n");
        cases.put("infinite", "v 0 0 1e999\n");
        for (var e : cases.entrySet()) {
            var f = write(e.getKey() + ".obj", e.getValue());
            var ex = assertThrows(ModelFormatException.class, () -> ObjReader.read(f), e.getKey());
            refused(ex, f, "offset");
        }
        // relative index reaches before the first vertex defined so far, even though later vertices exist
        var f = write("early.obj", "v 0 0 0\nf -1 -2 -3\nv 1 0 0\nv 0 1 0\n");
        refused(assertThrows(ModelFormatException.class, () -> ObjReader.read(f)), f, "relative index");
    }

    // ---------------------------------------------------------------- ply

    private static final String QUAD_PLY_HEAD = "ply\nformat ascii 1.0\ncomment c\nobj_info x\nelement vertex 4\n"
                                                + "property float x\nproperty float y\nproperty float z\n"
                                                + "property uchar red\nelement face 1\n"
                                                + "property list uchar int vertex_indices\nproperty int tag\n"
                                                + "element edge 1\nproperty int a\nproperty int b\nend_header\n";

    @Test
    void plyAsciiReadsAQuadSkippingOtherPropertiesAndElements() throws IOException {
        var f = write("q.ply", QUAD_PLY_HEAD + "0 0 0 9\n1 0 0 9\n1 1 0 9\n0 1 0 9\n4 0 1 2 3 77\n0 1\n");
        var m = PlyReader.read(f);
        assertEquals(4, m.vertexCount());
        assertEquals(2, m.triangleCount());
        assertEquals(1f, m.x(2));
        assertEquals(2, m.index(0, 2));
        assertEquals(3, m.index(1, 2));
    }

    @Test
    void plyBinaryLittleEndianRoundTripsAMesh() throws IOException {
        var mesh = ModelFixtures.sphere(6, 8, 2f, 1f, 1f, 1f);
        var f = ModelFixtures.writePlyBinary(dir.resolve("b.ply"), mesh);
        var m = PlyReader.read(f);
        assertEquals(mesh.vertexCount(), m.vertexCount());
        assertEquals(mesh.triangleCount(), m.triangleCount());
        for (int t = 0; t < mesh.triangleCount(); t++) {
            for (int c = 0; c < 3; c++) {
                assertEquals(mesh.index(t, c), m.index(t, c));
            }
        }
        for (int v = 0; v < mesh.vertexCount(); v++) {
            assertEquals(mesh.y(v), m.y(v));
        }
    }

    @Test
    void plyReadsDoublesAndVertexIndexSpelling() throws IOException {
        var head = "ply\nformat binary_little_endian 1.0\nelement vertex 3\nproperty double x\nproperty double y\n"
                   + "property double z\nelement face 1\nproperty list uchar ushort vertex_index\nend_header\n";
        var b = ByteBuffer.allocate(head.length() + 72 + 7).order(ByteOrder.LITTLE_ENDIAN);
        b.put(head.getBytes(StandardCharsets.ISO_8859_1));
        for (double d : new double[] {0, 0, 0, 1, 0, 0, 0, 1, 0.5}) {
            b.putDouble(d);
        }
        b.put((byte) 3).putShort((short) 0).putShort((short) 1).putShort((short) 2);
        var m = PlyReader.read(write("d.ply", b.array()));
        assertEquals(0.5f, m.z(2));
        assertEquals(1, m.triangleCount());
    }

    @Test
    void plyRefusesEachMalformedCase() throws IOException {
        var cube = ModelFixtures.cube(1);
        var bin = Files.readAllBytes(ModelFixtures.writePlyBinary(dir.resolve("src.ply"), cube));
        var cases = new java.util.LinkedHashMap<String, byte[]>();
        cases.put("magic", "plx\nformat ascii 1.0\nend_header\n".getBytes());
        cases.put("noEnd", "ply\nformat ascii 1.0\nelement vertex 1\n".getBytes());
        cases.put("noFormat", "ply\nelement vertex 1\nproperty float x\nend_header\n".getBytes());
        cases.put("bigEndian", ("ply\nformat binary_big_endian 1.0\nelement vertex 1\nproperty float x\nproperty float y"
                                + "\nproperty float z\nelement face 0\nproperty list uchar int vertex_indices\n"
                                + "end_header\n").getBytes());
        cases.put("unknownFormat", "ply\nformat utf8 1.0\nend_header\n".getBytes());
        cases.put("unknownType", ("ply\nformat ascii 1.0\nelement vertex 1\nproperty quad x\nend_header\n").getBytes());
        cases.put("noFace", ("ply\nformat ascii 1.0\nelement vertex 1\nproperty float x\nproperty float y\n"
                             + "property float z\nend_header\n0 0 0\n").getBytes());
        cases.put("noXyz", ("ply\nformat ascii 1.0\nelement vertex 1\nproperty float x\nelement face 0\n"
                            + "property list uchar int vertex_indices\nend_header\n0\n").getBytes());
        cases.put("indexOut", (QUAD_PLY_HEAD + "0 0 0 9\n1 0 0 9\n1 1 0 9\n0 1 0 9\n4 0 1 2 9 77\n0 1\n").getBytes());
        cases.put("twoVerticesFace", (QUAD_PLY_HEAD + "0 0 0 9\n1 0 0 9\n1 1 0 9\n0 1 0 9\n2 0 1 77\n0 1\n").getBytes());
        cases.put("extraValues", (QUAD_PLY_HEAD + "0 0 0 9 5\n1 0 0 9\n1 1 0 9\n0 1 0 9\n4 0 1 2 3 77\n0 1\n").getBytes());
        cases.put("tooFewRows", (QUAD_PLY_HEAD + "0 0 0 9\n1 0 0 9\n").getBytes());
        cases.put("hugeCount", ("ply\nformat ascii 1.0\nelement vertex 99999999\nproperty float x\nproperty float y\n"
                                + "property float z\nelement face 1\nproperty list uchar int vertex_indices\n"
                                + "end_header\n").getBytes());
        cases.put("truncatedBinary", java.util.Arrays.copyOf(bin, bin.length - 5));
        cases.put("nan", (QUAD_PLY_HEAD + "0 0 nan 9\n").getBytes());
        for (var e : cases.entrySet()) {
            var f = write(e.getKey() + ".ply", e.getValue());
            var ex = assertThrows(ModelFormatException.class, () -> PlyReader.read(f), e.getKey());
            refused(ex, f);
        }
        var f = write("be.ply", cases.get("bigEndian"));
        refused(assertThrows(ModelFormatException.class, () -> PlyReader.read(f)), f, "binary_big_endian");
    }

    // ---------------------------------------------------------------- hostile input (Luciferase-r8jrw)
    // Each case is a file a few hundred bytes long that, before the fix, ran for as long as a count said or died with
    // an error that is not a ModelFormatException. The class timeout is 60 seconds.

    private static final String PLY_BINARY_HEAD = "ply\nformat binary_little_endian 1.0\n";
    private static final String PLY_ASCII_HEAD = "ply\nformat ascii 1.0\n";
    private static final String TRIANGLE_VERTICES = "element vertex 3\nproperty float x\nproperty float y\n"
                                                      + "property float z\n";

    @Test
    void plyRefusesAnElementWithRowsAndNoProperties() throws IOException {
        // P1: binary rows of no properties take no bytes, so a count of 4e18 looped for as long as it said
        var f = write("noprops.ply", PLY_BINARY_HEAD + "element x 4000000000000000000\n" + TRIANGLE_VERTICES
                                     + "element face 0\nproperty list uchar int vertex_indices\nend_header\n");
        refused(assertThrows(ModelFormatException.class, () -> PlyReader.read(f)), f, "no properties");
        // the same element placed after the vertices and the faces
        var g = write("noprops2.ply", concat((PLY_BINARY_HEAD + TRIANGLE_VERTICES + "element face 0\n"
                                              + "property list uchar int vertex_indices\nelement x 7\nend_header\n")
                                                 .getBytes(StandardCharsets.ISO_8859_1), new byte[36]));
        refused(assertThrows(ModelFormatException.class, () -> PlyReader.read(g)), g, "no properties");
    }

    @Test
    void plyBoundsEveryElementCountByTheBytesThatRemain() throws IOException {
        // an element whose rows cannot fit in what is left of the file, binary and ascii, vertex and unknown element
        var cases = new java.util.LinkedHashMap<String, byte[]>();
        cases.put("binaryVertices", (PLY_BINARY_HEAD + "element vertex 3000000\nproperty float x\nproperty float y\n"
                                     + "property float z\nelement face 0\nproperty list uchar int vertex_indices\n"
                                     + "end_header\n").getBytes(StandardCharsets.ISO_8859_1));
        cases.put("binaryUnknown", concat((PLY_BINARY_HEAD + TRIANGLE_VERTICES + "element face 0\n"
                                           + "property list uchar int vertex_indices\nelement e 1000000000\n"
                                           + "property uchar a\nend_header\n").getBytes(StandardCharsets.ISO_8859_1),
                                          new byte[36]));
        cases.put("asciiUnknown", (PLY_ASCII_HEAD + TRIANGLE_VERTICES + "element face 0\n"
                                   + "property list uchar int vertex_indices\nelement e 3000000000\nproperty int a\n"
                                   + "end_header\n").getBytes(StandardCharsets.ISO_8859_1));
        cases.put("countPastLong", (PLY_ASCII_HEAD + "element vertex 99999999999999999999\nproperty float x\n"
                                    + "end_header\n").getBytes(StandardCharsets.ISO_8859_1));
        for (var e : cases.entrySet()) {
            var f = write(e.getKey() + ".ply", e.getValue());
            refused(assertThrows(ModelFormatException.class, () -> PlyReader.read(f), e.getKey()), f);
        }
    }

    @Test
    void plyRefusesAListCountThatWrapsABoundCheck() throws IOException {
        // P2: a count like 1e19 wrapped the bound checks and gave NegativeArraySizeException
        var asciiHead = PLY_ASCII_HEAD + TRIANGLE_VERTICES + "element face 1\nproperty list uchar int vertex_indices\n"
                        + "end_header\n0 0 0\n1 0 0\n0 1 0\n";
        for (var count : new String[] {"1e19", "9223372036854775807", "1e300", "-3", "2.5", "4294967296", "3000000000",
                                       "1e19000"}) {
            var f = write("count" + count.replace('.', '_') + ".ply", asciiHead + count + " 0 1 2\n");
            assertThrows(ModelFormatException.class, () -> PlyReader.read(f), "ascii list count " + count);
        }
        // binary: a uint count of 4294967295 and a int count of -1 against a few bytes
        for (var type : new String[] {"uint", "int"}) {
            var head = (PLY_BINARY_HEAD + TRIANGLE_VERTICES + "element face 1\nproperty list " + type
                        + " int vertex_indices\nend_header\n").getBytes(StandardCharsets.ISO_8859_1);
            var body = ByteBuffer.allocate(36 + 4 + 12).order(ByteOrder.LITTLE_ENDIAN);
            for (float v : new float[] {0, 0, 0, 1, 0, 0, 0, 1, 0}) {
                body.putFloat(v);
            }
            body.putInt(-1).putInt(0).putInt(1).putInt(2);
            var f = write("binary-" + type + ".ply", concat(head, body.array()));
            assertThrows(ModelFormatException.class, () -> PlyReader.read(f), "binary list count -1 as " + type);
        }
    }

    @Test
    void voxRefusesAGraphThatFansOutWithoutPlacingAnything() throws IOException {
        // V1: 40 groups, each listing the next twice, ending in an empty group: 2^40 visits and not one instance
        var v = new ModelFixtures.Vox(200).model(2, 2, 2, new int[] {0, 0, 0}).transform(0, 1, -1, false, null, null);
        for (int g = 1; g <= 40; g++) {
            v.group(g, g + 1, g + 1);
        }
        v.group(41);
        var f = write("fan.vox", v.bytes());
        refused(assertThrows(ModelFormatException.class, () -> VoxReader.read(f)), f, "node visits");
        // and one that places shapes at the bottom: the visit budget and the instance budget both guard it
        var w = new ModelFixtures.Vox(200).model(2, 2, 2, new int[] {0, 0, 0}).transform(0, 1, -1, false, null, null);
        for (int g = 1; g <= 40; g++) {
            w.group(g, g + 1, g + 1);
        }
        w.shape(41, 0);
        var f2 = write("fan2.vox", w.bytes());
        refused(assertThrows(ModelFormatException.class, () -> VoxReader.read(f2)), f2, "shape instances");
    }

    @Test
    void voxRefusesAFileThatDefinesMoreNodesModelsLayersOrChildReferencesThanItMayHold() throws IOException {
        // each is held in memory as it is read: 2,000,000 empty groups in 48 MB ran a 256 MB heap out of memory
        var nodes = new ModelFixtures.Vox(200).model(2, 2, 2, new int[] {0, 0, 0});
        for (int g = 0; g <= ModelLimits.MAX_VOX_NODES; g++) {
            nodes.group(g);
        }
        var f = write("nodes.vox", nodes.bytes());
        refused(assertThrows(ModelFormatException.class, () -> VoxReader.read(f)), f,
                "more than " + ModelLimits.MAX_VOX_NODES + " scene graph nodes");
        var models = new ModelFixtures.Vox(200);
        for (int m = 0; m <= ModelLimits.MAX_VOX_INSTANCES; m++) {
            models.model(2, 2, 2);
        }
        var g = write("models.vox", models.bytes());
        refused(assertThrows(ModelFormatException.class, () -> VoxReader.read(g)), g,
                "more than " + ModelLimits.MAX_VOX_INSTANCES + " models");
        var layers = new ModelFixtures.Vox(200).model(2, 2, 2, new int[] {0, 0, 0});
        for (int l = 0; l <= ModelLimits.MAX_VOX_NODES; l++) {
            layers.layer(l, true);
        }
        var h = write("layers.vox", layers.bytes());
        refused(assertThrows(ModelFormatException.class, () -> VoxReader.read(h)), h,
                "more than " + ModelLimits.MAX_VOX_NODES + " hidden layers");
        // child references: groups of 200,000 children (each under the chunk limit) past the total
        var refs = new ModelFixtures.Vox(200).model(2, 2, 2, new int[] {0, 0, 0});
        var kids = new int[200_000];
        for (int g2 = 0; g2 <= ModelLimits.MAX_VOX_VISITS / kids.length; g2++) {
            refs.group(g2, kids);
        }
        var i = write("refs.vox", refs.bytes());
        refused(assertThrows(ModelFormatException.class, () -> VoxReader.read(i)), i,
                "more than " + ModelLimits.MAX_VOX_VISITS + " child references");
        // and a file just inside the node limit is not refused for it (a chain of groups is another refusal)
        var ok = new ModelFixtures.Vox(200).model(2, 2, 2, new int[] {0, 0, 0});
        for (int g3 = 0; g3 < 1000; g3++) {
            ok.group(g3);
        }
        var j = write("fewnodes.vox", ok.bytes());
        var e = assertThrows(ModelFormatException.class, () -> VoxReader.read(j));
        assertFalse(e.getMessage().contains("more than"), e.getMessage());
    }

    @Test
    void voxRefusesATranslationOrAnExtentOutOfRange() throws IOException {
        // V2: int overflow in the placement arithmetic
        for (var t : new String[] {"2147483647 0 0", "-2147483648 0 0", "0 0 16777217"}) {
            var f = write("t" + t.hashCode() + ".vox",
                          new ModelFixtures.Vox(200).model(2, 2, 2, new int[] {0, 0, 0})
                                                    .transform(0, 1, -1, false, null, t).shape(1, 0).bytes());
            assertThrows(ModelFormatException.class, () -> VoxReader.read(f), "translation " + t);
        }
        // each translation in range and the sum of four out of it
        var nested = new ModelFixtures.Vox(200).model(2, 2, 2, new int[] {0, 0, 0});
        for (int i = 0; i < 4; i++) {
            nested.transform(2 * i, 2 * i + 1, -1, false, null, "8388608 0 0");
            if (i < 3) {
                nested.group(2 * i + 1, 2 * i + 2);
            }
        }
        nested.shape(7, 0);
        var f = write("nested.vox", nested.bytes());
        refused(assertThrows(ModelFormatException.class, () -> VoxReader.read(f), "four translations of 2^23"), f,
                "translations down the scene graph add up to");
        // two shapes 2^24 apart: every translation is in range and the model still spans over the extent limit
        var wide = new ModelFixtures.Vox(200).model(2, 2, 2, new int[] {0, 0, 0}).transform(0, 1, -1, false, null, null)
                                              .group(1, 2, 4)
                                              .transform(2, 3, -1, false, null, "-16777216 0 0").shape(3, 0)
                                              .transform(4, 5, -1, false, null, "16777216 0 0").shape(5, 0);
        var g = write("wide.vox", wide.bytes());
        refused(assertThrows(ModelFormatException.class, () -> VoxReader.read(g)), g, "spans");
    }

    @Test
    void voxRefusesAChunkOverItsKindsLimitBeforeAllocatingIt() throws IOException {
        // V3: the declared length is checked against the kind's maximum before a buffer of that size is made
        var big = new byte[(1 << 20) + 1];
        for (var kind : new String[] {"nTRN", "nGRP", "nSHP", "LAYR"}) {
            var f = write("big" + kind + ".vox", new ModelFixtures.Vox(200).chunk(kind, big).bytes());
            refused(assertThrows(ModelFormatException.class, () -> VoxReader.read(f)), f, "chunk '" + kind + "' holds",
                    "this reader accepts for it");
            // a chunk of exactly the limit is not refused for its length
            var ok = write("limit" + kind + ".vox", new ModelFixtures.Vox(200).chunk(kind, new byte[1 << 20]).bytes());
            try {
                VoxReader.read(ok);
            } catch (ModelFormatException e) {
                assertFalse(e.getMessage().contains("this reader accepts for it"), kind + ": " + e.getMessage());
            }
        }
        var g = write("bigsize.vox", new ModelFixtures.Vox(150).chunk("SIZE", new byte[13]).bytes());
        refused(assertThrows(ModelFormatException.class, () -> VoxReader.read(g)), g, "SIZE");
        // a length the file could hold but a heap could not: the chunk runs past the file, refused as such
        var h = write("hugechunk.vox", new byte[0]);
        var bytes = new ModelFixtures.Vox(150).model(2, 2, 2, new int[] {0, 0, 0}).bytes();
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(24, Integer.MAX_VALUE);
        Files.write(h, bytes);
        refused(assertThrows(ModelFormatException.class, () -> VoxReader.read(h)), h, "runs past");
        // a chunk the file does hold, over its kind's limit: the per-kind check refuses it before a buffer is made
        var xyzi = new byte[4 + 4 * ModelLimits.MAX_VOXELS + 4];
        var k = write("bigxyzi.vox", new ModelFixtures.Vox(150).chunk("SIZE", ModelFixtures.Vox.le(12).putInt(2).putInt(2).putInt(2).array())
                                                           .chunk("XYZI", xyzi).bytes());
        refused(assertThrows(ModelFormatException.class, () -> VoxReader.read(k)), k, "chunk 'XYZI' holds",
                "this reader accepts for it");
    }

    @Test
    void aMeshBuiltFromArraysRespectsTheVertexAndTriangleCaps() {
        // F8: SurfaceMesh.of is a way in that the readers' caps did not cover
        var tooManyVertices = new float[3 * (ModelLimits.MAX_VERTICES + 1)];
        var e = assertThrows(IllegalArgumentException.class, () -> SurfaceMesh.of(tooManyVertices, new int[] {0, 0, 0}));
        assertTrue(e.getMessage().contains(String.valueOf(ModelLimits.MAX_VERTICES)), e.getMessage());
        var triangles = new int[3 * (ModelLimits.MAX_TRIANGLES + 1)];
        var f = assertThrows(IllegalArgumentException.class, () -> SurfaceMesh.of(new float[9], triangles));
        assertTrue(f.getMessage().contains(String.valueOf(ModelLimits.MAX_TRIANGLES)), f.getMessage());
        // at the caps it is accepted
        assertEquals(3, SurfaceMesh.of(new float[9], new int[] {0, 1, 2}).vertexCount());
    }

    private static byte[] concat(byte[] a, byte[] b) {
        var c = java.util.Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, c, a.length, b.length);
        return c;
    }
}
