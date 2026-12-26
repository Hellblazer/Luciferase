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

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.concurrent.locks.ReadWriteLock;

/**
 * The library's way to the write gate of an index.
 * <p>
 * <b>Not API.</b> This class and {@link GatedReadWriteLock} are internal to the library, and may change or go in any
 * release.
 * <p>
 * An instance is given only for a lookup that a class in one of the library's packages made of itself. Without a
 * {@code module-info} the protection goes no further than that: a class declared in one of those packages, or
 * reflection, gets in, as it gets past package-private access.
 */
public final class GateAccess {

    private static final String     LIBRARY    = "com.hellblazer.luciferase.lucien";
    private static final GateAccess INSTANCE   = new GateAccess();
    private static final VarHandle  INDEX_LOCK = indexLock();

    private GateAccess() {
    }

    /**
     * @param caller {@link MethodHandles#lookup()}, made by the class that asks
     * @throws IllegalCallerException if that class is not one of the library's, or the lookup is not its own
     */
    public static GateAccess forLibrary(MethodHandles.Lookup caller) {
        var from = caller.lookupClass().getPackageName();
        // ORIGINAL: made by lookup() in that class, not borrowed with privateLookupIn or moved with in
        var own = (caller.lookupModes() & MethodHandles.Lookup.ORIGINAL) != 0;
        if (!own || !caller.hasFullPrivilegeAccess()
        || !(from.equals(LIBRARY) || from.startsWith(LIBRARY + "."))) {
            throw new IllegalCallerException("the write gate of an index is internal to the library");
        }
        return INSTANCE;
    }

    /**
     * The index's own lock. A copy made into an index is made under one hold of its write lock, and a forest query reads
     * a tree under one hold of its read lock.
     */
    public ReadWriteLock lock(AbstractSpatialIndex<?, ?, ?> index) {
        return (ReadWriteLock) INDEX_LOCK.get(index);
    }

    /** The gate in front of the writes to this index. */
    public GatedReadWriteLock.Gate gate(AbstractSpatialIndex<?, ?, ?> index) {
        return gate(lock(index));
    }

    /** The gate in front of this lock's write lock, or null when the lock has none. */
    public GatedReadWriteLock.Gate gate(ReadWriteLock lock) {
        return lock instanceof GatedReadWriteLock gated ? gated.gate() : null;
    }

    private static VarHandle indexLock() {
        try {
            return MethodHandles.privateLookupIn(AbstractSpatialIndex.class, MethodHandles.lookup())
                                .findVarHandle(AbstractSpatialIndex.class, "lock", ReadWriteLock.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}
