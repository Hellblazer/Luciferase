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
package com.hellblazer.luciferase.gpu;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Guards the per-fork LWJGL native extract path of render's surefire argLine (Luciferase-8znoq.77).
 *
 * <p>Two forks that extract LWJGL natives into one directory race on a half-written library. The pom
 * gives each fork the system property {@code org.lwjgl.system.SharedLibraryExtractPath} set to
 * {@code .../lwjgl-natives-${surefire.forkNumber}} through surefire's {@code systemPropertyVariables}.
 * If that property stops being substituted (it would still contain {@code ${}) or loses its fork
 * number, the fix would stop working without any test failing. The test is skipped only outside surefire,
 * as in an IDE run; inside a surefire fork an unset property fails it.</p>
 */
@DisplayName("8znoq.82: each surefire fork has its own LWJGL native extract directory")
class LwjglExtractPathTest {

    private static final String PROPERTY = "org.lwjgl.system.SharedLibraryExtractPath";

    @Test
    @DisplayName("the extract path is substituted and ends in lwjgl-natives-<fork number>")
    void extractPathIsPerFork() {
        var path = System.getProperty(PROPERTY);
        // Only an IDE run may lack the property. Under surefire a missing property means the pom lost it,
        // which must fail: a skip here would let the fix stop working unnoticed.
        var underSurefire = System.getProperty("surefire.test.class.path") != null
                            || System.getProperty("surefire.real.class.path") != null;
        Assumptions.assumeTrue(underSurefire || path != null, PROPERTY + " is not set (not run under surefire)");
        assertNotNull(path, PROPERTY + " is not set in a surefire fork: render/pom.xml must set it in systemPropertyVariables");

        assertFalse(path.contains("${"), PROPERTY + " still holds an unsubstituted placeholder: " + path);
        assertTrue(path.matches(".*[/\\\\]lwjgl-natives-\\d+"),
                PROPERTY + " must end in lwjgl-natives-<fork number>: " + path);
    }
}
