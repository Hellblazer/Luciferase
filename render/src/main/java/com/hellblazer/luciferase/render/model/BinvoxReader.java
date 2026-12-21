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

import com.hellblazer.luciferase.geometry.Point3i;

/**
 * Reader for Patrick Min's {@code .binvox} voxel files.
 *
 * <p>Source: <a href="https://www.patrickmin.com/binvox/binvox.html">BINVOX voxel file format specification</a>
 * (last modified 2015-12-17, with the version 2 note of April 2024). The file is an ASCII header ({@code #binvox 1},
 * {@code dim d d d}, optional {@code translate tx ty tz} and {@code scale s}, {@code data}) followed by pairs of
 * bytes: a value and a count (1 to 255) saying how often the value repeats. The voxel index is
 * {@code x * d * d + z * d + y}: y runs fastest, then z, then x. In version 1 a set voxel is 1; version 2 allows any
 * value from 1 to 255, and every value above 0 is read here as a set voxel.
 *
 * <p>The dense grid is never allocated: runs are walked and only the set voxels are kept, so a file declaring
 * {@code dim 4096} costs memory in proportion to its set voxels, which are capped at {@link ModelLimits#MAX_VOXELS}.
 * {@code translate} and {@code scale} are parsed and checked and not used, since the builder maps the occupied box to
 * the unit cube itself.
 *
 * <p>Refused, each with the file name and byte offset: a first line that is not {@code #binvox 1} or {@code 2}; a
 * header line other than {@code dim}, {@code translate}, {@code scale}, {@code data}; a missing {@code dim} or
 * {@code data}; dimensions that are not three equal integers from 1 to {@link ModelLimits#MAX_BINVOX_DIM}; a
 * non-numeric {@code translate} or {@code scale}; a count of 0; runs that add up to more than {@code d^3} (an
 * overflow) or less (truncated data); bytes after the last run; more set voxels than the cap.
 *
 * @author hal.hildebrand
 */
public final class BinvoxReader {

    private static final int MAX_HEADER_LINES = 16;

    private BinvoxReader() {
    }

    public static VoxelModel read(Path file) throws IOException {
        try (var in = ModelInput.open(file)) {
            return read(in);
        }
    }

    private static VoxelModel read(ModelInput in) throws IOException {
        long start = in.offset();
        var magic = in.readLine();
        if (magic == null || !(magic.equals("#binvox 1") || magic.equals("#binvox 2"))) {
            throw in.errorAt(start, "not a binvox file: the first line must be '#binvox 1' or '#binvox 2', found '"
                                    + printable(magic) + "'");
        }
        int dim = -1;
        boolean data = false;
        for (int n = 0; n < MAX_HEADER_LINES && !data; n++) {
            long at = in.offset();
            var line = in.readLine();
            if (line == null) {
                throw in.errorAt(at, "truncated header: no 'data' line");
            }
            var t = line.trim().split("\\s+");
            switch (t[0]) {
                case "dim" -> {
                    if (t.length != 4) {
                        throw in.errorAt(at, "'dim' needs three integers, found '" + printable(line) + "'");
                    }
                    int a = parseDim(in, at, t[1]), b = parseDim(in, at, t[2]), c = parseDim(in, at, t[3]);
                    if (a != b || b != c) {
                        throw in.errorAt(at, "dimensions must be equal, found " + a + " " + b + " " + c);
                    }
                    dim = a;
                }
                case "translate" -> {
                    if (t.length != 4) {
                        throw in.errorAt(at, "'translate' needs three numbers, found '" + printable(line) + "'");
                    }
                    for (int i = 1; i < 4; i++) {
                        parseNumber(in, at, t[i]);
                    }
                }
                case "scale" -> {
                    if (t.length != 2) {
                        throw in.errorAt(at, "'scale' needs one number, found '" + printable(line) + "'");
                    }
                    parseNumber(in, at, t[1]);
                }
                case "data" -> data = true;
                default -> throw in.errorAt(at, "unknown header line '" + printable(line) + "'");
            }
        }
        if (!data) {
            throw in.error("header has no 'data' line within " + MAX_HEADER_LINES + " lines");
        }
        if (dim < 0) {
            throw in.error("header has no 'dim' line");
        }

        long d = dim;
        long total = d * d * d;
        long position = 0;
        var voxels = new ArrayList<Point3i>();
        while (position < total) {
            long at = in.offset();
            int value = in.readU8();
            int count = in.read();
            if (count < 0) {
                throw in.errorAt(at, "truncated: a run has a value byte and no count byte");
            }
            if (count == 0) {
                throw in.errorAt(at, "run with count 0");
            }
            if (position + count > total) {
                throw in.errorAt(at, "run overflows the grid: " + count + " voxels from index " + position
                                     + " in a grid of " + total);
            }
            if (value != 0) {
                if (voxels.size() + count > ModelLimits.MAX_VOXELS) {
                    throw in.errorAt(at, "too many set voxels: over " + ModelLimits.MAX_VOXELS);
                }
                for (long idx = position; idx < position + count; idx++) {
                    long x = idx / (d * d);
                    long rem = idx - x * d * d;
                    long z = rem / d;
                    long y = rem - z * d;
                    voxels.add(new Point3i((int) x, (int) y, (int) z));
                }
            }
            position += count;
        }
        if (in.read() >= 0) {
            throw in.errorAt(in.offset() - 1, "data after the last run: the runs already fill the " + total
                                              + " voxel grid");
        }
        return VoxelModel.normalized(voxels);
    }

    private static int parseDim(ModelInput in, long at, String s) throws IOException {
        try {
            int v = Integer.parseInt(s);
            if (v < 1 || v > ModelLimits.MAX_BINVOX_DIM) {
                throw in.errorAt(at, "dimension " + v + " outside 1 to " + ModelLimits.MAX_BINVOX_DIM);
            }
            return v;
        } catch (NumberFormatException e) {
            throw in.errorAt(at, "dimension '" + printable(s) + "' is not an integer");
        }
    }

    private static void parseNumber(ModelInput in, long at, String s) throws IOException {
        try {
            double v = Double.parseDouble(s);
            if (Double.isNaN(v) || Double.isInfinite(v)) {
                throw new NumberFormatException();
            }
        } catch (NumberFormatException e) {
            throw in.errorAt(at, "'" + printable(s) + "' is not a number");
        }
    }

    static String printable(String s) {
        if (s == null) {
            return "<end of file>";
        }
        var sb = new StringBuilder();
        for (int i = 0; i < Math.min(s.length(), 40); i++) {
            char c = s.charAt(i);
            sb.append(c >= 32 && c < 127 ? c : '?');
        }
        return sb.toString();
    }
}
