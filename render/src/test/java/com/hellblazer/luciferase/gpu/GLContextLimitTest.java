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

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The per-JVM context guard of {@link GLComputeTestSupport} (Luciferase-8znoq.87), tested with a limit of 2
 * so no GL context is needed.
 */
@DisplayName("8znoq.87: a JVM that passes the per-process GL context limit fails with a message naming it")
class GLContextLimitTest {

    @Test
    @DisplayName("contexts up to the limit pass; the next one fails and names the limit")
    void passingTheLimitFails() {
        var counter = new AtomicInteger();

        assertDoesNotThrow(() -> GLComputeTestSupport.countContext(counter, 2));
        assertDoesNotThrow(() -> GLComputeTestSupport.countContext(counter, 2));
        var error = assertThrows(AssertionError.class, () -> GLComputeTestSupport.countContext(counter, 2));

        assertEquals(3, counter.get());
        assertTrue(error.getMessage().contains("per-process limit of 2"), error.getMessage());
        assertTrue(error.getMessage().contains("GL context 3"), error.getMessage());
        assertTrue(GLComputeTestSupport.MAX_CONTEXTS_PER_PROCESS < 189,
                   "the real limit must stay below the 189 cycles measured");
    }
}
