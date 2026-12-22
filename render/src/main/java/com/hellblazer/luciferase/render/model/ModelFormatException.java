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
 * A model file could not be read: the message names the file and, where one is known, the byte offset (text formats
 * also give the line) at which the reader gave up. The model readers throw this and nothing else for bad input, so a
 * caller never sees an index error or an out-of-memory error from a malformed or oversized file.
 *
 * @author hal.hildebrand
 */
public class ModelFormatException extends IOException {

    private final Path file;
    private final long offset;

    /**
     * @param file   the file
     * @param offset byte offset of the problem, or -1 when it is not tied to one
     * @param what   what is wrong
     */
    public ModelFormatException(Path file, long offset, String what) {
        super(file + (offset >= 0 ? " at offset " + offset : "") + ": " + what);
        this.file = file;
        this.offset = offset;
    }

    public Path file() {
        return file;
    }

    /** Byte offset of the problem, or -1. */
    public long offset() {
        return offset;
    }
}
