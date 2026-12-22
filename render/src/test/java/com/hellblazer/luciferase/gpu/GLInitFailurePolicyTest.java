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

import org.lwjgl.system.Platform;
import org.opentest4j.TestAbortedException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The skip-or-fail decision of {@link GLComputeTestSupport} when GLFW cannot give a GL context
 * (Luciferase-8znoq.82, .87). Real GLFW failure is not simulated; the decision and the skip-or-fail step
 * take their inputs as arguments.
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
        var init = GLInitFailurePolicy.message(Failure.INIT, "0x10009 Failed to detect any supported platform",
                                               "0x10009 Failed to detect any supported platform");
        assertTrue(init.contains("glfwInit"), init);
        assertTrue(init.contains("Failed to detect any supported platform"), init);
        assertEquals(1, occurrences(init, "Failed to detect any supported platform"),
                     "an identical first and last error is shown once: " + init);

        var window = GLInitFailurePolicy.message(Failure.WINDOW, "0x10009 GLX: Failed to create context",
                                                 "0x10009 GLX: Failed to create context");
        assertTrue(window.contains("glfwCreateWindow"), window);
        assertTrue(window.contains("GLX: Failed to create context"), window);
    }

    @Test
    @DisplayName("a first error that differs from the last is kept (8znoq.87 item 4)")
    void messageKeepsFirstAndLastError() {
        var text = GLInitFailurePolicy.message(Failure.WINDOW, "0x10006 GLX: No GLXFBConfigs returned",
                                               "0x10009 GLX: Failed to find a suitable GLXFBConfig");
        assertTrue(text.contains("No GLXFBConfigs returned"), text);
        assertTrue(text.contains("Failed to find a suitable GLXFBConfig"), text);
        assertTrue(text.indexOf("No GLXFBConfigs") < text.indexOf("Failed to find"),
                   "the first error is named before the last: " + text);
    }

    @Test
    @DisplayName("a missing GLFW error is reported as such, not as a blank")
    void messageWithoutGlfwError() {
        assertTrue(GLInitFailurePolicy.message(Failure.INIT, null, null).contains("no GLFW error"));
        assertTrue(GLInitFailurePolicy.message(Failure.WINDOW, "", "  ").contains("no GLFW error"));
    }

    @Test
    @DisplayName("only the exact value true marks CI")
    void isCiReadsTheEnvironmentValue() {
        assertTrue(GLInitFailurePolicy.isCi("true"));
        assertFalse(GLInitFailurePolicy.isCi(null));
        assertFalse(GLInitFailurePolicy.isCi(""));
        assertFalse(GLInitFailurePolicy.isCi("false"));
        assertFalse(GLInitFailurePolicy.isCi("1"));
        assertFalse(GLInitFailurePolicy.isCi("TRUE"), "GitHub Actions sets the lowercase value; a case-insensitive match would be new behaviour");
    }

    @Test
    @DisplayName("the fail outcome throws an AssertionError carrying the message (8znoq.87 item 5)")
    void failOutcomeThrowsAssertionError() {
        var error = assertThrows(AssertionError.class, () -> GLInitFailurePolicy.skipOrFail(
                Outcome.FAIL, Failure.INIT, "0x1000e Failed to detect any supported platform", "0x1000e same"));
        assertTrue(error.getMessage().contains("glfwInit"), error.getMessage());
        assertTrue(error.getMessage().contains("Failed to detect any supported platform"), error.getMessage());
    }

    @Test
    @DisplayName("the skip outcome aborts the test, it does not fail it")
    void skipOutcomeAbortsTheTest() {
        var aborted = assertThrows(TestAbortedException.class, () -> GLInitFailurePolicy.skipOrFail(
                Outcome.SKIP, Failure.WINDOW, "0x10006 GLX: No GLXFBConfigs returned", "0x10006 GLX: No GLXFBConfigs returned"));
        assertTrue(aborted.getMessage().contains("glfwCreateWindow"), aborted.getMessage());
    }

    @Test
    @DisplayName("a class outside the package that needs a context fails on Linux CI and skips elsewhere (ESVOGLComputeTest, r8jrw)")
    void aMessageOnlyOutcomeFailsOrSkips() {
        var error = assertThrows(AssertionError.class, () -> GLInitFailurePolicy.skipOrFail(Outcome.FAIL, "no context for the class"));
        assertEquals("no context for the class", error.getMessage());
        var aborted = assertThrows(TestAbortedException.class, () -> GLInitFailurePolicy.skipOrFail(Outcome.SKIP, "no context for the class"));
        assertTrue(aborted.getMessage().contains("no context for the class"), aborted.getMessage());
        assertTrue(java.lang.reflect.Modifier.isPublic(GLInitFailurePolicy.class.getModifiers()), "ESVOGLComputeTest is in another package");
    }

    @Test
    @DisplayName("the wiring from CI and the platform reaches the outcome: fails on non-macOS CI, skips elsewhere")
    void currentOutcomeFollowsEnvironment() {
        // ci-policy-read: currentOutcomeFollowsEnvironment computes the outcome the policy must give; the test runs in CI and asserts either branch
        var expectFail = "true".equals(System.getenv("CI")) && Platform.get() != Platform.MACOSX;
        assertEquals(expectFail ? Outcome.FAIL : Outcome.SKIP, GLInitFailurePolicy.currentOutcome());
        if (expectFail) {
            assertThrows(AssertionError.class,
                         () -> GLInitFailurePolicy.skipOrFail(Failure.INIT, "first", "last"));
        } else {
            assertThrows(TestAbortedException.class,
                         () -> GLInitFailurePolicy.skipOrFail(Failure.INIT, "first", "last"));
        }
    }

    private static int occurrences(String text, String part) {
        var count = 0;
        for (var at = text.indexOf(part); at >= 0; at = text.indexOf(part, at + part.length())) {
            count++;
        }
        return count;
    }
}
