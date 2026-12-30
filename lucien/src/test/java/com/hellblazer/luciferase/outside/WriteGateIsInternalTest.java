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
package com.hellblazer.luciferase.outside;

import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;
import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.internal.GateAccess;
import com.hellblazer.luciferase.lucien.internal.GatedReadWriteLock;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.prism.Prism;
import com.hellblazer.luciferase.lucien.pyramid.PyramidIndex;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandles;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The write gate of an index is the library's own. This class is in none of its packages, so it sees what a user of the
 * library sees.
 */
class WriteGateIsInternalTest {

    @Test
    void noPublicMethodOfAnIndexOrItsLockHandsOutAGate() {
        var handOuts = new ArrayList<String>();
        for (var type : List.of(Octree.class, Tetree.class, SFCArrayIndex.class, Prism.class, PyramidIndex.class,
                                GatedReadWriteLock.class)) {
            Arrays.stream(type.getMethods())
                  .filter(method -> ReentrantReadWriteLock.class.isAssignableFrom(method.getReturnType()))
                  .forEach(method -> handOuts.add(type.getSimpleName() + "." + method.getName()));
        }
        assertEquals(List.of(), handOuts);
    }

    @Test
    void aClassOutsideTheLibraryIsGivenNoAccessToTheGate() {
        assertThrows(IllegalCallerException.class, () -> GateAccess.forLibrary(MethodHandles.lookup()));
    }

    /** Any class on the class path can borrow a library class's private access, but not its own lookup. */
    @Test
    void aLookupBorrowedFromALibraryClassIsGivenNoAccess() throws IllegalAccessException {
        var borrowed = MethodHandles.privateLookupIn(Octree.class, MethodHandles.lookup());
        assertTrue(borrowed.hasFullPrivilegeAccess(), "the privilege check alone lets it in");

        assertThrows(IllegalCallerException.class, () -> GateAccess.forLibrary(borrowed));
    }

    /** A lookup moved into a library class, or a public one, is not that class's own. */
    @Test
    void aLookupThatIsNotTheLibraryClassesOwnIsGivenNoAccess() {
        for (var lookup : List.of(MethodHandles.lookup().in(AbstractSpatialIndex.class),
                                  MethodHandles.publicLookup().in(AbstractSpatialIndex.class))) {
            assertThrows(IllegalCallerException.class, () -> GateAccess.forLibrary(lookup));
        }
    }
}
