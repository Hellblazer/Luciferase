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

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * A file read from the front with a running byte offset, so every failure names where it happened. Reading past the
 * end is a {@link ModelFormatException} ("truncated"), never an index error.
 *
 * @author hal.hildebrand
 */
final class ModelInput implements AutoCloseable {

    private final Path        file;
    private final long        size;
    private final InputStream in;
    private long              offset;
    private int               line;
    private byte[]            lineBuf = new byte[256];

    private ModelInput(Path file, long size, InputStream in) {
        this.file = file;
        this.size = size;
        this.in = in;
    }

    static ModelInput open(Path file) throws IOException {
        long size;
        try {
            size = Files.size(file);
        } catch (IOException e) {
            throw new ModelFormatException(file, -1, "cannot read the file: " + e.getMessage());
        }
        if (size > ModelLimits.MAX_FILE_BYTES) {
            throw new ModelFormatException(file, -1, "file is " + size + " bytes, over the " + ModelLimits.MAX_FILE_BYTES
                                                     + " byte limit");
        }
        return new ModelInput(file, size, new BufferedInputStream(Files.newInputStream(file), 1 << 16));
    }

    Path file() {
        return file;
    }

    long size() {
        return size;
    }

    long offset() {
        return offset;
    }

    /** One-based number of the line last returned by {@link #readLine}. */
    int line() {
        return line;
    }

    long remaining() {
        return size - offset;
    }

    ModelFormatException error(String what) {
        return new ModelFormatException(file, offset, what);
    }

    ModelFormatException errorAt(long at, String what) {
        return new ModelFormatException(file, at, what);
    }

    /** Next byte, or -1 at the end of the file. */
    int read() throws IOException {
        int b = in.read();
        if (b >= 0) {
            offset++;
        }
        return b;
    }

    int readU8() throws IOException {
        int b = read();
        if (b < 0) {
            throw error("truncated: the file ends here");
        }
        return b;
    }

    void readFully(byte[] dst, int len) throws IOException {
        int done = 0;
        while (done < len) {
            int n = in.read(dst, done, len - done);
            if (n < 0) {
                throw errorAt(offset + done, "truncated: needed " + len + " bytes, the file ends after " + done);
            }
            done += n;
        }
        offset += len;
    }

    void skipFully(long n) throws IOException {
        if (n < 0 || n > remaining()) {
            throw error("truncated: cannot skip " + n + " bytes, " + remaining() + " remain");
        }
        long left = n;
        while (left > 0) {
            long skipped = in.skip(left);
            if (skipped <= 0) {
                if (in.read() < 0) {
                    throw error("truncated: the file ends here");
                }
                skipped = 1;
            }
            left -= skipped;
        }
        offset += n;
    }

    int readInt32LE() throws IOException {
        int b0 = readU8(), b1 = readU8(), b2 = readU8(), b3 = readU8();
        return b0 | b1 << 8 | b2 << 16 | b3 << 24;
    }

    /**
     * Next line without its terminator (LF, CRLF or a lone CR is not a terminator), or null at the end of the file.
     * A line over {@link ModelLimits#MAX_LINE_BYTES} is an error. The line number is advanced.
     */
    String readLine() throws IOException {
        long start = offset;
        int len = 0;
        byte[] buf = lineBuf;
        int b;
        while ((b = read()) >= 0) {
            if (b == '\n') {
                break;
            }
            if (len == buf.length) {
                if (len >= ModelLimits.MAX_LINE_BYTES) {
                    throw errorAt(start, "line longer than " + ModelLimits.MAX_LINE_BYTES + " bytes");
                }
                buf = java.util.Arrays.copyOf(buf, len * 2);
                lineBuf = buf;
            }
            buf[len++] = (byte) b;
        }
        if (b < 0 && len == 0) {
            return null;
        }
        line++;
        if (len > 0 && buf[len - 1] == '\r') {
            len--;
        }
        return new String(buf, 0, len, StandardCharsets.ISO_8859_1);
    }

    @Override
    public void close() throws IOException {
        in.close();
    }
}
