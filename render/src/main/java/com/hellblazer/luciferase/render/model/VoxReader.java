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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.hellblazer.luciferase.geometry.Point3i;

/**
 * Reader for MagicaVoxel {@code .vox} files.
 *
 * <p>Sources: <a href="https://github.com/ephtracy/voxel-model/blob/master/MagicaVoxel-file-format-vox.txt">
 * MagicaVoxel-file-format-vox.txt</a> (chunk structure, SIZE, XYZI) and
 * <a href="https://github.com/ephtracy/voxel-model/blob/master/MagicaVoxel-file-format-vox-extension.txt">
 * MagicaVoxel-file-format-vox-extension.txt</a> (DICT, ROTATION, nTRN, nGRP, nSHP, LAYR). The extension text does not
 * say where a model's origin is or how a rotation applies; both are taken from jpaver's open-source reader
 * (<a href="https://github.com/jpaver/opengametools">opengametools</a>, {@code ogt_vox.h}): a model's pivot is
 * {@code floor(size / 2)} and is subtracted before the transform, and the rotation byte gives the rows of a signed
 * permutation matrix {@code R} that is applied as {@code R * v}. This reader was not compared with MagicaVoxel itself.
 *
 * <p><b>What is read.</b> The file is {@code 'VOX '}, a version (150 or 200; others are refused) and a {@code MAIN}
 * chunk. Within it: {@code SIZE} and {@code XYZI} pairs are the models, in stored order (the model id is the
 * position). {@code XYZI} coordinates must lie inside the model's {@code SIZE}. {@code RGBA}, {@code PACK},
 * {@code MATL}, {@code rOBJ}, {@code rCAM}, {@code NOTE}, {@code IMAP} and any other chunk are skipped by their
 * length: color and material play no part in an occupancy tree.
 *
 * <p><b>Scene graph.</b> When the file has {@code nTRN}, {@code nGRP} or {@code nSHP} chunks (version 200), models
 * are placed by walking the graph from its single root: a transform's frame 0 {@code _r} and {@code _t} compose down
 * the path, a shape places its first model (frame 0), and a transform with {@code _hidden 1}, or on a layer that
 * {@code LAYR} marks hidden, is skipped with everything below it. A model used by several shapes is placed at each.
 * Animation frames after frame 0 are ignored. When there is no scene graph (version 150, or a file without one) every
 * model is placed at its stored coordinates and the result is the union.
 *
 * <p><b>Refused</b>, with the file name and byte offset: bad magic or version; a chunk whose length runs past the end
 * of the file; a first chunk that is not {@code MAIN}; {@code XYZI} before any {@code SIZE}; a voxel outside its
 * model; a count that does not match the chunk length; a string or dictionary larger than the chunk; a graph with a
 * missing node, a cycle, no root or several roots, an invalid rotation byte, a shape naming a model that is not in the
 * file; more than {@link ModelLimits#MAX_VOX_INSTANCES} instances; more than {@link ModelLimits#MAX_VOX_INSTANCES}
 * models, {@link ModelLimits#MAX_VOX_NODES} nodes or hidden layers, or {@link ModelLimits#MAX_VOX_VISITS} child
 * references (each held in memory as it is read); more than {@link ModelLimits#MAX_VOXELS} voxels stored or placed; a scene graph walk of more than {@link ModelLimits#MAX_VOX_VISITS} node visits (a group that lists
 * a child twice, forty times down, is 2^40 visits and places nothing: every visit is counted, not only the instances);
 * a transform that moves a component more than 2^24 voxels, alone or summed down a path; a placed model that spans more
 * than 2^20 voxels on one axis; a chunk longer than its kind allows, refused before a buffer of that length is made
 * ({@code SIZE} 12 bytes, {@code XYZI} {@code 4 + 4 * MAX_VOXELS}, any other 1 MiB).
 *
 * @author hal.hildebrand
 */
public final class VoxReader {

    private static final int MAX_STRING = 1 << 16;
    private static final int MAX_DICT   = 1 << 12;
    private static final int MAX_DEPTH  = 64;
    /** Largest content of a chunk that is not SIZE or XYZI: the dictionary and graph chunks are small. */
    private static final int MAX_CHUNK  = 1 << 20;
    /** The most any one translation component, or the sum down a path, may reach; keeps every coordinate in int. */
    private static final int MAX_TRANSLATION = 1 << 24;
    /** The longest side of the placed model. */
    private static final int MAX_EXTENT = 1 << 20;

    private VoxReader() {
    }

    public static VoxelModel read(Path file) throws IOException {
        try (var in = ModelInput.open(file)) {
            return read(in);
        }
    }

    private record Model(int sx, int sy, int sz, byte[] xyz) {
        int count() {
            return xyz.length / 3;
        }
    }

    private static final class Node {
        char                 kind;            // 'T' transform, 'G' group, 'S' shape
        int[]                children = new int[0];
        int                  layer = -1;
        boolean              hidden;
        int[]                r = {1, 0, 0, 0, 1, 0, 0, 0, 1};
        int[]                t = {0, 0, 0};
        int                  model = -1;
        long                 at;
    }

    private static VoxelModel read(ModelInput in) throws IOException {
        var magic = new byte[4];
        in.readFully(magic, 4);
        if (!new String(magic, StandardCharsets.ISO_8859_1).equals("VOX ")) {
            throw in.errorAt(0, "not a MagicaVoxel file: the first four bytes are not 'VOX '");
        }
        int version = in.readInt32LE();
        if (version != 150 && version != 200) {
            throw in.errorAt(4, "unsupported .vox version " + version + " (150 and 200 are read)");
        }
        long mainAt = in.offset();
        var id = chunkId(in);
        int contentLen = in.readInt32LE();
        int childLen = in.readInt32LE();
        if (!id.equals("MAIN")) {
            throw in.errorAt(mainAt, "the first chunk must be MAIN, found '" + id + "'");
        }
        if (contentLen < 0 || childLen < 0 || in.offset() + (long) contentLen + childLen > in.size()) {
            throw in.errorAt(mainAt, "MAIN chunk runs past the end of the file (content " + contentLen + ", children "
                                     + childLen + ", " + in.remaining() + " bytes remain)");
        }
        in.skipFully(contentLen);
        long mainEnd = in.offset() + childLen;

        var models = new ArrayList<Model>();
        var nodes = new HashMap<Integer, Node>();
        var hiddenLayers = new HashSet<Integer>();
        long[] childRefs = new long[1];
        int[] size = null;
        long storedVoxels = 0;

        while (in.offset() < mainEnd) {
            long at = in.offset();
            if (mainEnd - at < 12) {
                throw in.errorAt(at, "truncated chunk header");
            }
            var cid = chunkId(in);
            int n = in.readInt32LE();
            int m = in.readInt32LE();
            if (n < 0 || m < 0 || at + 12 + (long) n > mainEnd) {
                throw in.errorAt(at, "chunk '" + cid + "' runs past the end of its parent (content " + n + " bytes, "
                                     + (mainEnd - at - 12) + " remain)");
            }
            long bodyAt = in.offset();
            switch (cid) {
                case "SIZE" -> {
                    var c = body(in, n, bodyAt, cid, 12);
                    size = new int[] {c.int32("size x"), c.int32("size y"), c.int32("size z")};
                    for (int s : size) {
                        if (s < 1 || s > 1 << 16) {
                            throw c.error("model size " + s + " is outside 1 to 65536");
                        }
                    }
                }
                case "XYZI" -> {
                    if (size == null) {
                        throw in.errorAt(at, "XYZI chunk with no SIZE chunk before it");
                    }
                    var c = body(in, n, bodyAt, cid, 4 + 4 * ModelLimits.MAX_VOXELS);
                    int count = c.int32("voxel count");
                    if (count < 0 || (long) count * 4 != n - 4L) {
                        throw c.error("voxel count " + count + " does not match the chunk length " + n);
                    }
                    storedVoxels += count;
                    if (storedVoxels > ModelLimits.MAX_VOXELS) {
                        throw c.error("too many voxels: over " + ModelLimits.MAX_VOXELS);
                    }
                    var xyz = new byte[3 * count];
                    for (int i = 0; i < count; i++) {
                        long vAt = c.position();
                        int x = c.u8(), y = c.u8(), z = c.u8();
                        c.u8(); // color index
                        if (x >= size[0] || y >= size[1] || z >= size[2]) {
                            throw c.errorAt(vAt, "voxel (" + x + "," + y + "," + z + ") is outside the model size ("
                                                 + size[0] + "," + size[1] + "," + size[2] + ")");
                        }
                        xyz[3 * i] = (byte) x;
                        xyz[3 * i + 1] = (byte) y;
                        xyz[3 * i + 2] = (byte) z;
                    }
                    if (models.size() >= ModelLimits.MAX_VOX_INSTANCES) {
                        throw c.error("more than " + ModelLimits.MAX_VOX_INSTANCES + " models");
                    }
                    models.add(new Model(size[0], size[1], size[2], xyz));
                    size = null;
                }
                case "nTRN" -> {
                    var c = body(in, n, bodyAt, cid, MAX_CHUNK);
                    int nid = c.int32("node id");
                    var node = new Node();
                    node.kind = 'T';
                    node.at = at;
                    var attrs = c.dict();
                    node.hidden = "1".equals(attrs.get("_hidden"));
                    node.children = new int[] {c.int32("child id")};
                    c.int32("reserved id");
                    node.layer = c.int32("layer id");
                    int frames = c.int32("frame count");
                    if (frames < 1 || frames > MAX_DICT) {
                        throw c.error("frame count " + frames + " is outside 1 to " + MAX_DICT);
                    }
                    for (int f = 0; f < frames; f++) {
                        var fa = c.dict();
                        if (f == 0) {
                            if (fa.containsKey("_r")) {
                                node.r = rotation(c, fa.get("_r"));
                            }
                            if (fa.containsKey("_t")) {
                                node.t = translation(c, fa.get("_t"));
                            }
                        }
                    }
                    putNode(nodes, nid, node, c);
                }
                case "nGRP" -> {
                    var c = body(in, n, bodyAt, cid, MAX_CHUNK);
                    int nid = c.int32("node id");
                    var node = new Node();
                    node.kind = 'G';
                    node.at = at;
                    c.dict();
                    int kids = c.int32("child count");
                    if (kids < 0 || (long) kids * 4 > c.remaining()) {
                        throw c.error("child count " + kids + " does not fit the chunk");
                    }
                    if ((childRefs[0] += kids) > ModelLimits.MAX_VOX_VISITS) {
                        throw c.error("more than " + ModelLimits.MAX_VOX_VISITS + " child references in the graph");
                    }
                    node.children = new int[kids];
                    for (int i = 0; i < kids; i++) {
                        node.children[i] = c.int32("child id");
                    }
                    putNode(nodes, nid, node, c);
                }
                case "nSHP" -> {
                    var c = body(in, n, bodyAt, cid, MAX_CHUNK);
                    int nid = c.int32("node id");
                    var node = new Node();
                    node.kind = 'S';
                    node.at = at;
                    c.dict();
                    int count = c.int32("model count");
                    if (count < 1 || (long) count * 8 > c.remaining()) {
                        throw c.error("model count " + count + " does not fit the chunk");
                    }
                    for (int i = 0; i < count; i++) {
                        int mid = c.int32("model id");
                        c.dict();
                        if (i == 0) {
                            node.model = mid; // frame 0; later entries are animation frames
                        }
                    }
                    putNode(nodes, nid, node, c);
                }
                case "LAYR" -> {
                    var c = body(in, n, bodyAt, cid, MAX_CHUNK);
                    int lid = c.int32("layer id");
                    var attrs = c.dict();
                    if ("1".equals(attrs.get("_hidden"))) {
                        if (hiddenLayers.size() >= ModelLimits.MAX_VOX_NODES) {
                            throw c.error("more than " + ModelLimits.MAX_VOX_NODES + " hidden layers");
                        }
                        hiddenLayers.add(lid);
                    }
                }
                default -> in.skipFully(n);
            }
            if (in.offset() != bodyAt + n) {
                // body() consumed its content through a cursor; account for any bytes the cursor left
                in.skipFully(bodyAt + n - in.offset());
            }
        }

        var raw = new ArrayList<Point3i>();
        if (nodes.isEmpty()) {
            for (var model : models) {
                emit(in, raw, model, new int[] {1, 0, 0, 0, 1, 0, 0, 0, 1}, new int[3], false);
            }
        } else {
            place(in, models, nodes, hiddenLayers, raw);
        }
        var model = VoxelModel.normalized(raw);
        if (model.grid() > MAX_EXTENT) {
            throw in.errorAt(0, "the placed model spans " + model.grid() + " voxels on one axis, over the " + MAX_EXTENT
                                + " this reader accepts");
        }
        return model;
    }

    private static void putNode(Map<Integer, Node> nodes, int id, Node node, Cursor c) throws IOException {
        if (nodes.size() >= ModelLimits.MAX_VOX_NODES) {
            throw c.error("more than " + ModelLimits.MAX_VOX_NODES + " scene graph nodes");
        }
        if (nodes.put(id, node) != null) {
            throw c.error("node id " + id + " is defined twice");
        }
    }

    private static void place(ModelInput in, List<Model> models, Map<Integer, Node> nodes, Set<Integer> hiddenLayers,
                              List<Point3i> out) throws IOException {
        var referenced = new HashSet<Integer>();
        for (var e : nodes.entrySet()) {
            for (int child : e.getValue().children) {
                referenced.add(child);
            }
        }
        var roots = new ArrayList<Integer>();
        for (int id : nodes.keySet()) {
            if (!referenced.contains(id)) {
                roots.add(id);
            }
        }
        if (roots.size() != 1) {
            throw in.errorAt(0, "the scene graph must have exactly one root node, found " + roots.size());
        }
        var counter = new int[2]; // [0] shape instances, [1] node visits
        walk(in, models, nodes, hiddenLayers, roots.get(0), new int[] {1, 0, 0, 0, 1, 0, 0, 0, 1}, new int[3], 0,
             counter, out, new HashSet<>());
    }

    private static void walk(ModelInput in, List<Model> models, Map<Integer, Node> nodes, Set<Integer> hiddenLayers,
                             int id, int[] r, int[] t, int depth, int[] instances, List<Point3i> out,
                             Set<Integer> onPath) throws IOException {
        var node = nodes.get(id);
        if (node == null) {
            throw in.errorAt(0, "the scene graph names node " + id + ", which is not in the file");
        }
        if (++instances[1] > ModelLimits.MAX_VOX_VISITS) {
            throw in.errorAt(node.at, "the scene graph walk passed " + ModelLimits.MAX_VOX_VISITS
                                      + " node visits: a group lists a child more than once, or the graph fans out "
                                      + "far more than a scene should");
        }
        if (depth > MAX_DEPTH || !onPath.add(id)) {
            throw in.errorAt(node.at, "the scene graph is cyclic or deeper than " + MAX_DEPTH + " at node " + id);
        }
        switch (node.kind) {
            case 'T' -> {
                if (node.hidden || hiddenLayers.contains(node.layer)) {
                    break;
                }
                // world = r * (R * p + T) + t
                int[] r2 = mul(r, node.r);
                long[] t2l = {(long) r[0] * node.t[0] + (long) r[1] * node.t[1] + (long) r[2] * node.t[2] + t[0],
                              (long) r[3] * node.t[0] + (long) r[4] * node.t[1] + (long) r[5] * node.t[2] + t[1],
                              (long) r[6] * node.t[0] + (long) r[7] * node.t[1] + (long) r[8] * node.t[2] + t[2]};
                for (long component : t2l) {
                    if (Math.abs(component) > MAX_TRANSLATION) {
                        throw in.errorAt(node.at, "the translations down the scene graph add up to " + component
                                                  + ", outside +-" + MAX_TRANSLATION);
                    }
                }
                int[] t2 = {(int) t2l[0], (int) t2l[1], (int) t2l[2]};
                walk(in, models, nodes, hiddenLayers, node.children[0], r2, t2, depth + 1, instances, out, onPath);
            }
            case 'G' -> {
                for (int child : node.children) {
                    walk(in, models, nodes, hiddenLayers, child, r, t, depth + 1, instances, out, onPath);
                }
            }
            default -> {
                if (node.model < 0 || node.model >= models.size()) {
                    throw in.errorAt(node.at, "shape node " + id + " names model " + node.model
                                              + ", but the file holds " + models.size() + " models");
                }
                if (++instances[0] > ModelLimits.MAX_VOX_INSTANCES) {
                    throw in.errorAt(node.at, "more than " + ModelLimits.MAX_VOX_INSTANCES + " shape instances");
                }
                emit(in, out, models.get(node.model), r, t, true);
            }
        }
        onPath.remove(id);
    }

    private static void emit(ModelInput in, List<Point3i> out, Model m, int[] r, int[] t, boolean pivot)
    throws IOException {
        int px = pivot ? m.sx / 2 : 0, py = pivot ? m.sy / 2 : 0, pz = pivot ? m.sz / 2 : 0;
        if (out.size() + (long) m.count() > ModelLimits.MAX_VOXELS) {
            throw in.errorAt(0, "too many voxels placed: over " + ModelLimits.MAX_VOXELS);
        }
        for (int i = 0; i < m.count(); i++) {
            int x = (m.xyz[3 * i] & 0xFF) - px, y = (m.xyz[3 * i + 1] & 0xFF) - py, z = (m.xyz[3 * i + 2] & 0xFF) - pz;
            out.add(new Point3i(r[0] * x + r[1] * y + r[2] * z + t[0], r[3] * x + r[4] * y + r[5] * z + t[1],
                                r[6] * x + r[7] * y + r[8] * z + t[2]));
        }
    }

    private static int[] mul(int[] a, int[] b) {
        var c = new int[9];
        for (int i = 0; i < 3; i++) {
            for (int j = 0; j < 3; j++) {
                c[3 * i + j] = a[3 * i] * b[j] + a[3 * i + 1] * b[3 + j] + a[3 * i + 2] * b[6 + j];
            }
        }
        return c;
    }

    /** The {@code _r} byte: row 0 and 1 name the non-zero column in bits 0-1 and 2-3, bits 4-6 are the row signs. */
    private static int[] rotation(Cursor c, String text) throws IOException {
        int bits;
        try {
            bits = Integer.parseInt(text.trim());
        } catch (NumberFormatException e) {
            throw c.error("rotation '" + BinvoxReader.printable(text) + "' is not an integer");
        }
        int r0 = bits & 3, r1 = (bits >> 2) & 3;
        if (bits < 0 || bits > 127 || r0 > 2 || r1 > 2 || r0 == r1) {
            throw c.error("invalid rotation byte " + bits);
        }
        int r2 = 3 - r0 - r1;
        var m = new int[9];
        m[3 * 0 + r0] = (bits & 16) != 0 ? -1 : 1;
        m[3 * 1 + r1] = (bits & 32) != 0 ? -1 : 1;
        m[3 * 2 + r2] = (bits & 64) != 0 ? -1 : 1;
        return m;
    }

    private static int[] translation(Cursor c, String text) throws IOException {
        var parts = text.trim().split("\\s+");
        if (parts.length != 3) {
            throw c.error("translation '" + BinvoxReader.printable(text) + "' is not three integers");
        }
        var t = new int[3];
        try {
            for (int i = 0; i < 3; i++) {
                t[i] = Integer.parseInt(parts[i]);
            }
        } catch (NumberFormatException e) {
            throw c.error("translation '" + BinvoxReader.printable(text) + "' is not three integers");
        }
        for (int v : t) {
            if (Math.abs((long) v) > MAX_TRANSLATION) {
                throw c.error("translation component " + v + " is outside +-" + MAX_TRANSLATION);
            }
        }
        return t;
    }

    private static String chunkId(ModelInput in) throws IOException {
        var b = new byte[4];
        in.readFully(b, 4);
        return new String(b, StandardCharsets.ISO_8859_1);
    }

    /** Read a chunk's content into a cursor that reports absolute file offsets. */
    private static Cursor body(ModelInput in, int n, long bodyAt, String id, int max) throws IOException {
        if (n > max) {
            throw in.errorAt(bodyAt - 12, "chunk '" + id + "' holds " + n + " bytes, over the " + max
                                          + " this reader accepts for it");
        }
        var bytes = new byte[n];
        in.readFully(bytes, n);
        return new Cursor(in.file(), bytes, bodyAt);
    }

    /** A bounded little-endian reader over one chunk's content. */
    private static final class Cursor {
        private final Path   file;
        private final byte[] b;
        private final long   base;
        private int          p;

        Cursor(Path file, byte[] b, long base) {
            this.file = file;
            this.b = b;
            this.base = base;
        }

        long position() {
            return base + p;
        }

        int remaining() {
            return b.length - p;
        }

        ModelFormatException error(String what) {
            return new ModelFormatException(file, base + p, what);
        }

        ModelFormatException errorAt(long at, String what) {
            return new ModelFormatException(file, at, what);
        }

        int u8() throws IOException {
            if (p >= b.length) {
                throw error("truncated chunk content");
            }
            return b[p++] & 0xFF;
        }

        int int32(String what) throws IOException {
            if (remaining() < 4) {
                throw error("truncated chunk content: no room for " + what);
            }
            int v = (b[p] & 0xFF) | (b[p + 1] & 0xFF) << 8 | (b[p + 2] & 0xFF) << 16 | (b[p + 3] & 0xFF) << 24;
            p += 4;
            return v;
        }

        String string() throws IOException {
            int len = int32("string length");
            if (len < 0 || len > MAX_STRING || len > remaining()) {
                throw error("string length " + len + " does not fit the chunk");
            }
            var s = new String(b, p, len, StandardCharsets.UTF_8);
            p += len;
            return s;
        }

        Map<String, String> dict() throws IOException {
            int n = int32("dictionary size");
            if (n < 0 || n > MAX_DICT || (long) n * 8 > remaining()) {
                throw error("dictionary of " + n + " entries does not fit the chunk");
            }
            var m = new HashMap<String, String>();
            for (int i = 0; i < n; i++) {
                var k = string();
                m.put(k, string());
            }
            return m;
        }
    }
}
