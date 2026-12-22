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
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

/**
 * Writes an output file so that a failed write leaves nothing under the output's name: the content goes to a sibling
 * file that is moved into place when it is complete. The sibling is created with the permissions a plain create would
 * give (the process's umask), not the owner-only mode {@link Files#createTempFile} uses, so the moved file looks like
 * one written directly.
 */
public final class AtomicOutput {

    /** Fills the file it is given. */
    @FunctionalInterface
    public interface Writer {
        void write(Path file) throws IOException;
    }

    private AtomicOutput() {
    }

    /**
     * Write {@code target} through {@code writer}. The parent directory is made when it is missing. On any failure the
     * sibling is removed and the target is as it was.
     */
    public static void write(Path target, Writer writer) throws IOException {
        var absolute = target.toAbsolutePath();
        var parent = absolute.getParent();
        Files.createDirectories(parent);
        var temp = parent.resolve("." + absolute.getFileName() + "." + UUID.randomUUID() + ".tmp");
        Files.newOutputStream(temp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).close();
        try {
            writer.write(temp);
            try {
                Files.move(temp, absolute, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, absolute, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
