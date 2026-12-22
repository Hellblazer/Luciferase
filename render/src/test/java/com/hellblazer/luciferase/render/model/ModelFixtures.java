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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Set;

import com.hellblazer.luciferase.geometry.Point3i;

/**
 * Small model files written by the tests themselves: meshes (a cube, a UV sphere) and writers for each of the four
 * formats, so no fixture file is checked in.
 */
public final class ModelFixtures {

    private ModelFixtures() {
    }

    /** The sphere the build tests use: bounding box exactly [-3,3] x [-3,3] x [-3,3] shifted, 24 stacks, 48 slices. */
    public static SurfaceMesh sphere() {
        return sphere(24, 48, 3f, 10f, -5f, 2f);
    }

    /** The cube [0,s]^3, 8 vertices, 12 triangles. */
    public static SurfaceMesh cube(float s) {
        float[] v = {0, 0, 0, s, 0, 0, s, s, 0, 0, s, 0, 0, 0, s, s, 0, s, s, s, s, 0, s, s};
        int[] t = {0, 2, 1, 0, 3, 2, 4, 5, 6, 4, 6, 7, 0, 1, 5, 0, 5, 4, 3, 7, 6, 3, 6, 2, 0, 4, 7, 0, 7, 3, 1, 2, 6,
                   1, 6, 5};
        return SurfaceMesh.of(v, t);
    }

    /** A UV sphere of radius r about (cx, cy, cz): two poles and {@code stacks - 1} rings of {@code slices} points. */
    public static SurfaceMesh sphere(int stacks, int slices, float r, float cx, float cy, float cz) {
        int rings = stacks - 1;
        float[] v = new float[3 * (2 + rings * slices)];
        int n = 0;
        v[n++] = cx;
        v[n++] = cy + r;
        v[n++] = cz;
        for (int i = 1; i <= rings; i++) {
            double phi = Math.PI * i / stacks;
            for (int j = 0; j < slices; j++) {
                double theta = 2 * Math.PI * j / slices;
                v[n++] = (float) (cx + r * Math.sin(phi) * Math.cos(theta));
                v[n++] = (float) (cy + r * Math.cos(phi));
                v[n++] = (float) (cz + r * Math.sin(phi) * Math.sin(theta));
            }
        }
        v[n++] = cx;
        v[n++] = cy - r;
        v[n++] = cz;
        int bottom = 1 + rings * slices;
        var tri = new int[3 * (2 * slices + 2 * (rings - 1) * slices)];
        int k = 0;
        for (int j = 0; j < slices; j++) {
            tri[k++] = 0;
            tri[k++] = 1 + (j + 1) % slices;
            tri[k++] = 1 + j;
        }
        for (int i = 0; i < rings - 1; i++) {
            for (int j = 0; j < slices; j++) {
                int a = 1 + i * slices + j, b = 1 + i * slices + (j + 1) % slices;
                int c = a + slices, d = b + slices;
                tri[k++] = a;
                tri[k++] = b;
                tri[k++] = c;
                tri[k++] = b;
                tri[k++] = d;
                tri[k++] = c;
            }
        }
        for (int j = 0; j < slices; j++) {
            int a = 1 + (rings - 1) * slices + j, b = 1 + (rings - 1) * slices + (j + 1) % slices;
            tri[k++] = a;
            tri[k++] = b;
            tri[k++] = bottom;
        }
        return SurfaceMesh.of(v, tri);
    }

    public static Path writeObj(Path file, SurfaceMesh m) throws IOException {
        var sb = new StringBuilder("# test mesh\n");
        for (int i = 0; i < m.vertexCount(); i++) {
            sb.append("v ").append(m.x(i)).append(' ').append(m.y(i)).append(' ').append(m.z(i)).append('\n');
        }
        for (int t = 0; t < m.triangleCount(); t++) {
            sb.append("f ").append(m.index(t, 0) + 1).append(' ').append(m.index(t, 1) + 1).append(' ')
              .append(m.index(t, 2) + 1).append('\n');
        }
        Files.writeString(file, sb);
        return file;
    }

    public static Path writePlyAscii(Path file, SurfaceMesh m) throws IOException {
        var sb = new StringBuilder("ply\nformat ascii 1.0\ncomment test\nelement vertex ").append(m.vertexCount())
                                                                                       .append("\nproperty float x\nproperty float y\nproperty float z\nelement face ")
                                                                                       .append(m.triangleCount())
                                                                                       .append("\nproperty list uchar int vertex_indices\nend_header\n");
        for (int i = 0; i < m.vertexCount(); i++) {
            sb.append(m.x(i)).append(' ').append(m.y(i)).append(' ').append(m.z(i)).append('\n');
        }
        for (int t = 0; t < m.triangleCount(); t++) {
            sb.append("3 ").append(m.index(t, 0)).append(' ').append(m.index(t, 1)).append(' ').append(m.index(t, 2))
              .append('\n');
        }
        Files.writeString(file, sb);
        return file;
    }

    public static Path writePlyBinary(Path file, SurfaceMesh m) throws IOException {
        var head = "ply\nformat binary_little_endian 1.0\nelement vertex " + m.vertexCount()
                   + "\nproperty float x\nproperty float y\nproperty float z\nproperty uchar red\nelement face "
                   + m.triangleCount() + "\nproperty list uchar uint vertex_indices\nend_header\n";
        var buf = ByteBuffer.allocate(head.length() + m.vertexCount() * 13 + m.triangleCount() * 13)
                            .order(ByteOrder.LITTLE_ENDIAN);
        buf.put(head.getBytes(StandardCharsets.ISO_8859_1));
        for (int i = 0; i < m.vertexCount(); i++) {
            buf.putFloat(m.x(i)).putFloat(m.y(i)).putFloat(m.z(i)).put((byte) 200);
        }
        for (int t = 0; t < m.triangleCount(); t++) {
            buf.put((byte) 3).putInt(m.index(t, 0)).putInt(m.index(t, 1)).putInt(m.index(t, 2));
        }
        Files.write(file, java.util.Arrays.copyOf(buf.array(), buf.position()));
        return file;
    }

    /** A binvox file of dim d holding the given voxels, runs split at 255. */
    public static byte[] binvox(int d, int version, Collection<Point3i> voxels) {
        var set = Set.copyOf(voxels);
        var out = new ByteArrayOutputStream();
        var head = "#binvox " + version + "\ndim " + d + " " + d + " " + d + "\ntranslate 0 0 0\nscale 1\ndata\n";
        out.writeBytes(head.getBytes(StandardCharsets.US_ASCII));
        int runValue = -1, run = 0;
        for (int x = 0; x < d; x++) {
            for (int z = 0; z < d; z++) {
                for (int y = 0; y < d; y++) {
                    int value = set.contains(new Point3i(x, y, z)) ? 1 : 0;
                    if (value == runValue && run < 255) {
                        run++;
                    } else {
                        if (run > 0) {
                            out.write(runValue);
                            out.write(run);
                        }
                        runValue = value;
                        run = 1;
                    }
                }
            }
        }
        out.write(runValue);
        out.write(run);
        return out.toByteArray();
    }

    /** A growing .vox file: header, MAIN with the chunks appended. */
    public static final class Vox {
        private final ByteArrayOutputStream children = new ByteArrayOutputStream();
        private final int                   version;

        public Vox(int version) {
            this.version = version;
        }

        public static ByteBuffer le(int n) {
            return ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN);
        }

        public Vox chunk(String id, byte[] content) {
            var h = le(12);
            h.put(id.getBytes(StandardCharsets.ISO_8859_1)).putInt(content.length).putInt(0);
            children.writeBytes(h.array());
            children.writeBytes(content);
            return this;
        }

        public Vox model(int sx, int sy, int sz, int[]... xyz) {
            var s = le(12).putInt(sx).putInt(sy).putInt(sz);
            chunk("SIZE", s.array());
            var b = le(4 + 4 * xyz.length).putInt(xyz.length);
            for (var v : xyz) {
                b.put((byte) v[0]).put((byte) v[1]).put((byte) v[2]).put((byte) 1);
            }
            return chunk("XYZI", b.array());
        }

        public static void str(ByteArrayOutputStream o, String s) {
            o.writeBytes(le(4).putInt(s.length()).array());
            o.writeBytes(s.getBytes(StandardCharsets.UTF_8));
        }

        public static byte[] dict(String... kv) {
            var o = new ByteArrayOutputStream();
            o.writeBytes(le(4).putInt(kv.length / 2).array());
            for (var s : kv) {
                str(o, s);
            }
            return o.toByteArray();
        }

        /** nTRN: id, attributes, child, layer, one frame with the given _r and _t (either may be null). */
        public Vox transform(int id, int child, int layer, boolean hidden, String r, String t) {
            var o = new ByteArrayOutputStream();
            o.writeBytes(le(4).putInt(id).array());
            o.writeBytes(hidden ? dict("_hidden", "1") : dict());
            o.writeBytes(le(16).putInt(child).putInt(-1).putInt(layer).putInt(1).array());
            if (r != null && t != null) {
                o.writeBytes(dict("_r", r, "_t", t));
            } else if (t != null) {
                o.writeBytes(dict("_t", t));
            } else {
                o.writeBytes(dict());
            }
            return chunk("nTRN", o.toByteArray());
        }

        public Vox group(int id, int... kids) {
            var o = new ByteArrayOutputStream();
            o.writeBytes(le(4).putInt(id).array());
            o.writeBytes(dict());
            var b = le(4 + 4 * kids.length).putInt(kids.length);
            for (int k : kids) {
                b.putInt(k);
            }
            o.writeBytes(b.array());
            return chunk("nGRP", o.toByteArray());
        }

        public Vox shape(int id, int model) {
            var o = new ByteArrayOutputStream();
            o.writeBytes(le(4).putInt(id).array());
            o.writeBytes(dict());
            o.writeBytes(le(8).putInt(1).putInt(model).array());
            o.writeBytes(dict());
            return chunk("nSHP", o.toByteArray());
        }

        public Vox layer(int id, boolean hidden) {
            var o = new ByteArrayOutputStream();
            o.writeBytes(le(4).putInt(id).array());
            o.writeBytes(hidden ? dict("_hidden", "1") : dict());
            o.writeBytes(le(4).putInt(-1).array());
            return chunk("LAYR", o.toByteArray());
        }

        public byte[] bytes() {
            var kids = children.toByteArray();
            var h = le(8 + 12).put("VOX ".getBytes(StandardCharsets.ISO_8859_1)).putInt(version);
            h.put("MAIN".getBytes(StandardCharsets.ISO_8859_1)).putInt(0).putInt(kids.length);
            var out = new ByteArrayOutputStream();
            out.writeBytes(h.array());
            out.writeBytes(kids);
            return out.toByteArray();
        }

        public Path write(Path file) throws IOException {
            Files.write(file, bytes());
            return file;
        }
    }
}
