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

/**
 * Reader for Wavefront {@code .obj} meshes.
 *
 * <p>Source: <a href="https://paulbourke.net/dataformats/obj/">Object Files (.obj)</a>, the Wavefront Advanced
 * Visualizer appendix. Read: {@code v x y z} (a fourth {@code w} and trailing colors are ignored) and {@code f}
 * faces of three or more vertices in the forms {@code v}, {@code v/vt}, {@code v//vn} and {@code v/vt/vn}. Positive
 * indices count from the top of the file (1-based); negative indices count back from the last vertex defined before the
 * face, so {@code -1} is the vertex just above. A line ending in a backslash continues on the next line. A polygon of
 * {@code n} vertices becomes the fan {@code (0,i,i+1)}.
 *
 * <p>Ignored: {@code vt}, {@code vn}, {@code vp}, {@code g}, {@code o}, {@code s}, {@code usemtl}, {@code mtllib},
 * points ({@code p}), lines ({@code l}), curves and surfaces, comments, and any other statement. Materials, normals
 * and texture coordinates play no part in an occupancy tree.
 *
 * <p>Refused, with the file name, byte offset and line: coordinates that are not numbers; a face with fewer than
 * three vertices; an index of 0, not an integer, or out of range (a positive index is checked against the vertices of
 * the whole file, a negative one against the vertices before the face); more than {@link ModelLimits#MAX_VERTICES}
 * vertices or {@link ModelLimits#MAX_TRIANGLES} triangles; a line over {@link ModelLimits#MAX_LINE_BYTES} bytes.
 *
 * @author hal.hildebrand
 */
public final class ObjReader {

    private ObjReader() {
    }

    public static SurfaceMesh read(Path file) throws IOException {
        try (var in = ModelInput.open(file)) {
            return read(in);
        }
    }

    private static SurfaceMesh read(ModelInput in) throws IOException {
        var mesh = new SurfaceMesh();
        int[] corners = new int[16];
        // Positive indices are checked against the final vertex count, so remember where the faces' worst one is.
        long maxPositive = -1;
        long maxPositiveAt = -1;
        int maxPositiveLine = 0;
        while (true) {
            long at = in.offset();
            var text = in.readLine();
            if (text == null) {
                break;
            }
            var sb = new StringBuilder(text);
            while (sb.length() > 0 && sb.charAt(sb.length() - 1) == '\\') {
                sb.setLength(sb.length() - 1);
                var more = in.readLine();
                if (more == null) {
                    break;
                }
                sb.append(' ').append(more);
                if (sb.length() > ModelLimits.MAX_LINE_BYTES) {
                    throw in.errorAt(at, "continued line longer than " + ModelLimits.MAX_LINE_BYTES + " bytes");
                }
            }
            int c = 0;
            while (c < sb.length() && Character.isWhitespace(sb.charAt(c))) {
                c++;
            }
            if (c >= sb.length() || sb.charAt(c) == '#') {
                continue;
            }
            var tok = sb.substring(c).trim().split("\\s+");
            switch (tok[0]) {
                case "v" -> {
                    if (tok.length < 4) {
                        throw in.errorAt(at, "line " + in.line() + ": a vertex needs x y z");
                    }
                    if (mesh.vertexCount() >= ModelLimits.MAX_VERTICES) {
                        throw in.errorAt(at, "line " + in.line() + ": more than " + ModelLimits.MAX_VERTICES
                                             + " vertices");
                    }
                    mesh.addVertex(number(in, at, tok[1]), number(in, at, tok[2]), number(in, at, tok[3]));
                }
                case "f" -> {
                    int n = tok.length - 1;
                    if (n < 3) {
                        throw in.errorAt(at, "line " + in.line() + ": a face needs at least 3 vertices, found " + n);
                    }
                    if (n > corners.length) {
                        corners = new int[Math.max(n, 2 * corners.length)];
                    }
                    for (int i = 0; i < n; i++) {
                        var part = tok[i + 1];
                        int slash = part.indexOf('/');
                        var head = slash < 0 ? part : part.substring(0, slash);
                        int idx;
                        try {
                            idx = Integer.parseInt(head);
                        } catch (NumberFormatException e) {
                            throw in.errorAt(at, "line " + in.line() + ": face index '"
                                                 + BinvoxReader.printable(head) + "' is not an integer");
                        }
                        if (idx == 0) {
                            throw in.errorAt(at, "line " + in.line() + ": face index 0 (OBJ indices start at 1)");
                        }
                        if (idx < 0) {
                            long abs = (long) mesh.vertexCount() + idx;
                            if (abs < 0) {
                                throw in.errorAt(at, "line " + in.line() + ": relative index " + idx + " reaches before "
                                                     + "the first of the " + mesh.vertexCount()
                                                     + " vertices defined so far");
                            }
                            corners[i] = (int) abs;
                        } else {
                            corners[i] = idx - 1;
                            if (idx - 1 > maxPositive) {
                                maxPositive = idx - 1;
                                maxPositiveAt = at;
                                maxPositiveLine = in.line();
                            }
                        }
                    }
                    if (mesh.triangleCount() + (long) (n - 2) > ModelLimits.MAX_TRIANGLES) {
                        throw in.errorAt(at, "line " + in.line() + ": more than " + ModelLimits.MAX_TRIANGLES
                                             + " triangles");
                    }
                    for (int i = 1; i + 1 < n; i++) {
                        mesh.addTriangle(corners[0], corners[i], corners[i + 1]);
                    }
                }
                default -> {
                }
            }
        }
        if (maxPositive >= mesh.vertexCount()) {
            throw in.errorAt(maxPositiveAt, "line " + maxPositiveLine + ": face index " + (maxPositive + 1)
                                            + " but the file defines only " + mesh.vertexCount() + " vertices");
        }
        return mesh;
    }

    static float number(ModelInput in, long at, String s) throws IOException {
        try {
            float v = Float.parseFloat(s);
            if (Float.isNaN(v) || Float.isInfinite(v)) {
                throw new NumberFormatException();
            }
            return v;
        } catch (NumberFormatException e) {
            throw in.errorAt(at, "line " + in.line() + ": '" + BinvoxReader.printable(s) + "' is not a finite number");
        }
    }
}
