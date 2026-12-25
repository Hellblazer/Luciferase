/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.lucien.internal;

import java.util.concurrent.locks.ReadWriteLock;

/**
 * The write gate of an index refused a write: its tree has left its forest or is split. It tells this refusal from any
 * other failure.
 * <p>
 * <b>Not API.</b> This class is internal to the library, and may change or go in any release. A caller sees it as the
 * {@link IllegalStateException} it is.
 *
 * @author hal.hildebrand
 */
public final class WriteRefusedException extends IllegalStateException {

    private static final long serialVersionUID = 1L;

    private final transient GatedReadWriteLock.Gate gate;

    WriteRefusedException(String message, GatedReadWriteLock.Gate gate) {
        super(message);
        this.gate = gate;
    }

    /** Whether it was the gate of {@code lock} that refused. */
    public boolean isFrom(ReadWriteLock lock) {
        return lock instanceof GatedReadWriteLock gated && gated.gate() == gate;
    }
}
