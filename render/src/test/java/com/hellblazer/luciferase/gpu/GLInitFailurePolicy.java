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

/**
 * Decides whether a GLFW failure in {@link GLComputeTestSupport} skips the test or fails it
 * (Luciferase-8znoq.82).
 *
 * <p>A Linux CI runner installs xvfb and Mesa, so there a failed {@code glfwInit} or a NULL window is
 * an environment fault that must not pass as a skipped test. macOS is capped at GL 4.1 and a developer
 * machine may have no display, so those keep the skip.</p>
 */
final class GLInitFailurePolicy {

    /** Which GLFW step failed. */
    enum Failure {
        INIT("glfwInit returned false"),
        WINDOW("glfwCreateWindow returned NULL for a GL 4.3 core context");

        private final String what;

        Failure(String what) {
            this.what = what;
        }
    }

    /** What the test does about it. */
    enum Outcome {
        SKIP,
        FAIL
    }

    private GLInitFailurePolicy() {
    }

    /** CI on a platform other than macOS fails; everything else skips. */
    static Outcome decide(boolean ci, boolean macOS) {
        return ci && !macOS ? Outcome.FAIL : Outcome.SKIP;
    }

    /** The text of the failure or skip: the failing step and the last GLFW error, if any. */
    static String message(Failure failure, String glfwError) {
        var error = glfwError == null || glfwError.isBlank() ? "no GLFW error was reported" : glfwError;
        return "GL context unavailable: " + failure.what + " (" + error + ")";
    }
}
