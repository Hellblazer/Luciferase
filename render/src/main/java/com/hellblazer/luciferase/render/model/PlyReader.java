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
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Reader for {@code .ply} meshes (Stanford polygon format), {@code ascii} and {@code binary_little_endian}.
 *
 * <p>Source: <a href="https://paulbourke.net/dataformats/ply/">PLY - Polygon File Format</a>. The header is lines of
 * {@code ply}, {@code format <kind> 1.0}, {@code comment ...}, {@code element <name> <count>}, {@code property <type>
 * <name>}, {@code property list <count type> <item type> <name>} and {@code end_header}. Scalar types are {@code char
 * uchar short ushort int uint float double}; the newer spellings {@code int8 uint8 int16 uint16 int32 uint32 float32
 * float64} are accepted too. A face's vertex list is {@code vertex_indices} (what most writers use) or
 * {@code vertex_index} (what the specification's examples use); a face of {@code n} vertices becomes the triangle fan
 * {@code (0,i,i+1)}, as the specification describes.
 *
 * <p>Read: the {@code vertex} element's {@code x}, {@code y}, {@code z} (any numeric type) and the {@code face}
 * element's vertex list. Every other property and element (colors, normals, edges, materials, other lists) is skipped
 * by its declared size.
 *
 * <p>Refused, with the file name and byte offset: a first line other than {@code ply}; no {@code format}, or a format
 * other than the two read ({@code binary_big_endian} is refused by name); no {@code end_header}; an unknown property
 * type; a header with no {@code vertex} element with x, y, z or no {@code face} element with a vertex list; a vertex or
 * triangle count over {@link ModelLimits#MAX_VERTICES} or {@link ModelLimits#MAX_TRIANGLES}; a face with fewer than 3
 * vertices; an index outside the declared vertex count; a row with the wrong number of values; truncated data; a
 * line over {@link ModelLimits#MAX_LINE_BYTES} bytes.
 *
 * @author hal.hildebrand
 */
public final class PlyReader {

    private static final int MAX_HEADER_LINES = 4096;

    private PlyReader() {
    }

    private record Type(String name, int size, boolean floating, boolean signed) {
    }

    private record Property(String name, Type type, Type countType) {
        boolean isList() {
            return countType != null;
        }
    }

    private static final class Element {
        final String         name;
        final long           count;
        final List<Property> props = new ArrayList<>();

        Element(String name, long count) {
            this.name = name;
            this.count = count;
        }
    }

    public static SurfaceMesh read(Path file) throws IOException {
        try (var in = ModelInput.open(file)) {
            return read(in);
        }
    }

    private static Type type(ModelInput in, long at, String name) throws IOException {
        return switch (name) {
            case "char", "int8" -> new Type(name, 1, false, true);
            case "uchar", "uint8" -> new Type(name, 1, false, false);
            case "short", "int16" -> new Type(name, 2, false, true);
            case "ushort", "uint16" -> new Type(name, 2, false, false);
            case "int", "int32" -> new Type(name, 4, false, true);
            case "uint", "uint32" -> new Type(name, 4, false, false);
            case "float", "float32" -> new Type(name, 4, true, true);
            case "double", "float64" -> new Type(name, 8, true, true);
            default -> throw in.errorAt(at, "unknown property type '" + BinvoxReader.printable(name) + "'");
        };
    }

    private static SurfaceMesh read(ModelInput in) throws IOException {
        long at = in.offset();
        var first = in.readLine();
        if (first == null || !first.trim().equals("ply")) {
            throw in.errorAt(at, "not a PLY file: the first line must be 'ply', found '" + BinvoxReader.printable(first)
                                 + "'");
        }
        String format = null;
        var elements = new ArrayList<Element>();
        boolean ended = false;
        for (int n = 0; n < MAX_HEADER_LINES && !ended; n++) {
            at = in.offset();
            var line = in.readLine();
            if (line == null) {
                throw in.errorAt(at, "truncated header: no 'end_header'");
            }
            var t = line.trim().split("\\s+");
            switch (t[0]) {
                case "format" -> {
                    if (t.length != 3) {
                        throw in.errorAt(at, "'format' needs a kind and a version, found '" + BinvoxReader.printable(line)
                                             + "'");
                    }
                    format = t[1];
                }
                case "comment", "obj_info", "" -> {
                }
                case "element" -> {
                    if (t.length != 3) {
                        throw in.errorAt(at, "'element' needs a name and a count, found '"
                                             + BinvoxReader.printable(line) + "'");
                    }
                    long count;
                    try {
                        count = Long.parseLong(t[2]);
                    } catch (NumberFormatException e) {
                        throw in.errorAt(at, "element count '" + BinvoxReader.printable(t[2]) + "' is not an integer");
                    }
                    if (count < 0) {
                        throw in.errorAt(at, "negative element count " + count);
                    }
                    elements.add(new Element(t[1], count));
                }
                case "property" -> {
                    if (elements.isEmpty()) {
                        throw in.errorAt(at, "'property' before any 'element'");
                    }
                    var el = elements.get(elements.size() - 1);
                    if (t.length == 5 && t[1].equals("list")) {
                        el.props.add(new Property(t[4], type(in, at, t[3]), type(in, at, t[2])));
                    } else if (t.length == 3) {
                        el.props.add(new Property(t[2], type(in, at, t[1]), null));
                    } else {
                        throw in.errorAt(at, "malformed property line '" + BinvoxReader.printable(line) + "'");
                    }
                }
                case "end_header" -> ended = true;
                default -> throw in.errorAt(at, "unknown header line '" + BinvoxReader.printable(line) + "'");
            }
        }
        if (!ended) {
            throw in.error("no 'end_header' within " + MAX_HEADER_LINES + " header lines");
        }
        if (format == null) {
            throw in.error("the header has no 'format' line");
        }
        boolean ascii;
        switch (format) {
            case "ascii" -> ascii = true;
            case "binary_little_endian" -> ascii = false;
            case "binary_big_endian" -> throw in.error("format binary_big_endian is not supported (ascii and "
                                                       + "binary_little_endian are)");
            default -> throw in.error("unknown format '" + BinvoxReader.printable(format) + "'");
        }

        Element vertexEl = null, faceEl = null;
        for (var el : elements) {
            if (el.name.equals("vertex") && vertexEl == null) {
                vertexEl = el;
            } else if (el.name.equals("face") && faceEl == null) {
                faceEl = el;
            }
        }
        if (vertexEl == null || faceEl == null) {
            throw in.error("the header needs a 'vertex' element and a 'face' element");
        }
        int xi = indexOf(vertexEl, "x"), yi = indexOf(vertexEl, "y"), zi = indexOf(vertexEl, "z");
        if (xi < 0 || yi < 0 || zi < 0 || vertexEl.props.get(xi).isList() || vertexEl.props.get(yi).isList()
            || vertexEl.props.get(zi).isList()) {
            throw in.error("the 'vertex' element needs scalar properties x, y and z");
        }
        int fi = indexOf(faceEl, "vertex_indices");
        if (fi < 0) {
            fi = indexOf(faceEl, "vertex_index");
        }
        if (fi < 0 || !faceEl.props.get(fi).isList()) {
            throw in.error("the 'face' element needs a list property 'vertex_indices' (or 'vertex_index')");
        }
        if (vertexEl.count > ModelLimits.MAX_VERTICES) {
            throw in.error("the header declares " + vertexEl.count + " vertices, over the limit of "
                           + ModelLimits.MAX_VERTICES);
        }
        if (faceEl.count > ModelLimits.MAX_TRIANGLES) {
            throw in.error("the header declares " + faceEl.count + " faces, over the limit of "
                           + ModelLimits.MAX_TRIANGLES);
        }

        var mesh = new SurfaceMesh();
        var values = new double[vertexEl.props.size()];
        for (var el : elements) {
            boolean isVertex = el == vertexEl, isFace = el == faceEl;
            checkRows(in, el, ascii);
            for (long row = 0; row < el.count; row++) {
                if (ascii) {
                    long rowAt = in.offset();
                    var line = in.readLine();
                    if (line == null) {
                        throw in.errorAt(rowAt, "truncated: element '" + el.name + "' has " + el.count + " rows, the "
                                                + "file ends after " + row);
                    }
                    var tok = line.trim().isEmpty() ? new String[0] : line.trim().split("\\s+");
                    int p = 0;
                    for (int pi = 0; pi < el.props.size(); pi++) {
                        var prop = el.props.get(pi);
                        if (!prop.isList()) {
                            if (p >= tok.length) {
                                throw in.errorAt(rowAt, "row " + row + " of '" + el.name + "' has too few values");
                            }
                            double v = parse(in, rowAt, tok[p++]);
                            if (isVertex) {
                                values[pi] = v;
                            }
                        } else {
                            if (p >= tok.length) {
                                throw in.errorAt(rowAt, "row " + row + " of '" + el.name + "' has too few values");
                            }
                            long n = listCount(in, rowAt, row, el, parse(in, rowAt, tok[p++]));
                            if (n > tok.length - p) {
                                throw in.errorAt(rowAt, "row " + row + " of '" + el.name + "': list of " + n
                                                        + " does not fit the line");
                            }
                            if (isFace && pi == fi) {
                                if (n < 3) {
                                    throw in.errorAt(rowAt, "face " + row + " has " + n + " vertices, needs 3");
                                }
                                if (n > ModelLimits.MAX_TRIANGLES - mesh.triangleCount() + 2L) {
                                    throw in.errorAt(rowAt, "more than " + ModelLimits.MAX_TRIANGLES + " triangles");
                                }
                                int[] idx = new int[(int) n];
                                for (int i = 0; i < n; i++) {
                                    idx[i] = vertexIndex(in, rowAt, parse(in, rowAt, tok[p + i]), vertexEl.count);
                                }
                                for (int i = 1; i + 1 < n; i++) {
                                    mesh.addTriangle(idx[0], idx[i], idx[i + 1]);
                                }
                            }
                            p += (int) n;
                        }
                    }
                    if (p != tok.length) {
                        throw in.errorAt(rowAt, "row " + row + " of '" + el.name + "' has " + (tok.length - p)
                                                + " more values than its properties");
                    }
                    if (isVertex) {
                        addVertex(in, rowAt, mesh, values[xi], values[yi], values[zi]);
                    }
                } else {
                    long rowAt = in.offset();
                    for (int pi = 0; pi < el.props.size(); pi++) {
                        var prop = el.props.get(pi);
                        if (!prop.isList()) {
                            double v = binary(in, prop.type);
                            if (isVertex) {
                                values[pi] = v;
                            }
                        } else {
                            long n = listCount(in, rowAt, row, el, binary(in, prop.countType));
                            if (n > in.remaining() / prop.type.size) {
                                throw in.errorAt(rowAt, "row " + row + " of '" + el.name + "': list of " + n
                                                        + " does not fit the file");
                            }
                            if (isFace && pi == fi) {
                                if (n < 3) {
                                    throw in.errorAt(rowAt, "face " + row + " has " + n + " vertices, needs 3");
                                }
                                if (n > ModelLimits.MAX_TRIANGLES - mesh.triangleCount() + 2L) {
                                    throw in.errorAt(rowAt, "more than " + ModelLimits.MAX_TRIANGLES + " triangles");
                                }
                                int[] idx = new int[(int) n];
                                for (int i = 0; i < n; i++) {
                                    idx[i] = vertexIndex(in, rowAt, binary(in, prop.type), vertexEl.count);
                                }
                                for (int i = 1; i + 1 < n; i++) {
                                    mesh.addTriangle(idx[0], idx[i], idx[i + 1]);
                                }
                            } else {
                                in.skipFully(n * prop.type.size);
                            }
                        }
                    }
                    if (isVertex) {
                        addVertex(in, rowAt, mesh, values[xi], values[yi], values[zi]);
                    }
                }
            }
        }
        return mesh;
    }

    /**
     * A list count as read: it must be a whole number of at least 0. A value past the range of a long is
     * {@code Long.MAX_VALUE}, which every bound check after this refuses; none of them does arithmetic on it.
     */
    private static long listCount(ModelInput in, long at, long row, Element el, double d) throws IOException {
        if (!(d == Math.rint(d)) || Double.isInfinite(d) || d < 0) {
            throw in.errorAt(at, "row " + row + " of '" + el.name + "': list count " + d
                                 + " is not a whole number of at least 0");
        }
        return d >= 9.2e18 ? Long.MAX_VALUE : (long) d;
    }

    /**
     * Refuse an element whose declared rows cannot be in the rest of the file: a row takes at least one byte (a line
     * in ascii), and in binary at least the sizes of its scalars and list counts. An element with rows and no
     * properties takes no bytes in binary, so a count of billions would loop for as long as the count says; that is
     * refused outright.
     */
    private static void checkRows(ModelInput in, Element el, boolean ascii) throws IOException {
        if (el.count == 0) {
            return;
        }
        long least = 0;
        for (var prop : el.props) {
            least += prop.isList() ? prop.countType.size : prop.type.size;
        }
        if (ascii) {
            least = 1;
        } else if (least == 0) {
            throw in.error("element '" + el.name + "' declares " + el.count + " rows and has no properties, so its rows "
                           + "take no bytes");
        }
        if (el.count > in.remaining() / least) {
            throw in.error("element '" + el.name + "' declares " + el.count + " rows of at least " + least
                           + " bytes, and only " + in.remaining() + " bytes remain");
        }
    }

    private static void addVertex(ModelInput in, long at, SurfaceMesh mesh, double x, double y, double z)
    throws IOException {
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
            throw in.errorAt(at, "vertex " + mesh.vertexCount() + " has a coordinate that is not a finite number");
        }
        mesh.addVertex((float) x, (float) y, (float) z);
    }

    private static int indexOf(Element el, String name) {
        for (int i = 0; i < el.props.size(); i++) {
            if (el.props.get(i).name.equals(name)) {
                return i;
            }
        }
        return -1;
    }

    private static double parse(ModelInput in, long at, String s) throws IOException {
        try {
            double v = Double.parseDouble(s);
            if (Double.isNaN(v) || Double.isInfinite(v)) {
                throw new NumberFormatException();
            }
            return v;
        } catch (NumberFormatException e) {
            throw in.errorAt(at, "'" + BinvoxReader.printable(s) + "' is not a finite number");
        }
    }

    private static int vertexIndex(ModelInput in, long at, double v, long vertexCount) throws IOException {
        if (v != Math.rint(v) || v < 0 || v >= vertexCount) {
            throw in.errorAt(at, "vertex index " + v + " is outside the " + vertexCount + " vertices");
        }
        return (int) v;
    }

    /** One little-endian scalar. */
    private static double binary(ModelInput in, Type t) throws IOException {
        long bits = 0;
        for (int i = 0; i < t.size; i++) {
            bits |= (long) in.readU8() << (8 * i);
        }
        if (t.floating) {
            return t.size == 4 ? Float.intBitsToFloat((int) bits) : Double.longBitsToDouble(bits);
        }
        if (t.signed) {
            int shift = 64 - 8 * t.size;
            return (bits << shift) >> shift;
        }
        return bits;
    }
}
