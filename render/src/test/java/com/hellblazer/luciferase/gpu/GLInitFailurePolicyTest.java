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

import com.hellblazer.luciferase.gpu.GLInitFailurePolicy.Failure;
import com.hellblazer.luciferase.gpu.GLInitFailurePolicy.Outcome;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The skip-or-fail decision of {@link GLComputeTestSupport} when GLFW cannot give a GL context
 * (Luciferase-8znoq.82). Real GLFW failure is not simulated; the decision is a pure function.
 */
@DisplayName("8znoq.82: GLFW failure is a skip off CI and on macOS, a failure on non-macOS CI")
class GLInitFailurePolicyTest {

    @Test
    @DisplayName("CI on a non-macOS platform fails")
    void ciOnLinuxFails() {
        assertEquals(Outcome.FAIL, GLInitFailurePolicy.decide(true, false));
    }

    @Test
    @DisplayName("CI on macOS skips (macOS is capped at GL 4.1)")
    void ciOnMacSkips() {
        assertEquals(Outcome.SKIP, GLInitFailurePolicy.decide(true, true));
    }

    @Test
    @DisplayName("outside CI a developer machine may have no display: skip on Linux")
    void localLinuxSkips() {
        assertEquals(Outcome.SKIP, GLInitFailurePolicy.decide(false, false));
    }

    @Test
    @DisplayName("outside CI on macOS skips")
    void localMacSkips() {
        assertEquals(Outcome.SKIP, GLInitFailurePolicy.decide(false, true));
    }

    @Test
    @DisplayName("the failure message names the failing step and carries the GLFW error text")
    void messageCarriesGlfwError() {
        var init = GLInitFailurePolicy.message(Failure.INIT, "0x10009 Failed to detect any supported platform");
        assertTrue(init.contains("glfwInit"), init);
        assertTrue(init.contains("Failed to detect any supported platform"), init);

        var window = GLInitFailurePolicy.message(Failure.WINDOW, "0x10009 GLX: Failed to create context");
        assertTrue(window.contains("glfwCreateWindow"), window);
        assertTrue(window.contains("GLX: Failed to create context"), window);
    }

    @Test
    @DisplayName("a missing GLFW error is reported as such, not as a blank")
    void messageWithoutGlfwError() {
        assertTrue(GLInitFailurePolicy.message(Failure.INIT, null).contains("no GLFW error"));
        assertTrue(GLInitFailurePolicy.message(Failure.WINDOW, "").contains("no GLFW error"));
    }
}
