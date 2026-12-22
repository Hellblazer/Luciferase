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
import org.lwjgl.system.Platform;

/**
 * Decides whether a GLFW failure in {@link GLComputeTestSupport} skips the test or fails it
 * (Luciferase-8znoq.82), and carries out the decision.
 *
 * <p>A Linux CI runner installs xvfb and Mesa, so there a failed {@code glfwInit} or a NULL window is
 * an environment fault that must not pass as a skipped test. macOS is capped at GL 4.1 and a developer
 * machine may have no display, so those keep the skip.</p>
 *
 * <p>{@link #currentOutcome()} is the only place that reads the {@code CI} variable; the decision and the
 * skip-or-fail step take their inputs as arguments, so the fail branch can be tested without a display
 * (Luciferase-8znoq.87). {@code GLComputeTestSupport} also reads the platform, to pick the macOS window
 * hint.</p>
 */
public final class GLInitFailurePolicy {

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

    /** True when the {@code CI} environment variable is exactly {@code true}, as GitHub Actions sets it. */
    static boolean isCi(String ciEnvironmentValue) {
        return "true".equals(ciEnvironmentValue);
    }

    /** CI on a platform other than macOS fails; everything else skips. */
    static Outcome decide(boolean ci, boolean macOS) {
        return ci && !macOS ? Outcome.FAIL : Outcome.SKIP;
    }

    /** The outcome for this process: reads the {@code CI} variable and the platform. */
    static Outcome currentOutcome() {
        // ci-policy-read: currentOutcome picks fail or skip for a GLFW failure: on a Linux CI runner it fails the test; only macOS and a machine off CI skip
        return decide(isCi(System.getenv("CI")), Platform.get() == Platform.MACOSX);
    }

    /**
     * The text of the failure or skip: the failing step and the GLFW errors. GLFW reports the cause of a
     * failed window first and follows it with secondary errors, so both the first and the last error are
     * kept; one text is shown when they are the same.
     */
    static String message(Failure failure, String firstGlfwError, String lastGlfwError) {
        return "GL context unavailable: " + failure.what + " (" + describeErrors(firstGlfwError, lastGlfwError) + ")";
    }

    private static String describeErrors(String first, String last) {
        var hasFirst = first != null && !first.isBlank();
        var hasLast = last != null && !last.isBlank();
        if (!hasFirst && !hasLast) {
            return "no GLFW error was reported";
        }
        if (!hasFirst || !hasLast || first.equals(last)) {
            return hasFirst ? first : last;
        }
        return "first " + first + "; last " + last;
    }

    /**
     * Fail with an {@link AssertionError} or abort the test through {@link Assumptions}, as {@code outcome}
     * says. Does not return normally.
     */
    static void skipOrFail(Outcome outcome, Failure failure, String firstGlfwError, String lastGlfwError) {
        var message = message(failure, firstGlfwError, lastGlfwError);
        if (outcome == Outcome.FAIL) {
            throw new AssertionError(message);
        }
        Assumptions.assumeTrue(false, message);
    }

    /** Fail or skip with {@code message} as {@code outcome} says. Does not return normally. */
    static void skipOrFail(Outcome outcome, String message) {
        if (outcome == Outcome.FAIL) {
            throw new AssertionError(message);
        }
        Assumptions.assumeTrue(false, message);
    }

    /**
     * For a test class outside this package that needs a GL context the base class could not make
     * ({@code ESVOGLComputeTest}, Luciferase-r8jrw): fails on a Linux CI runner, where xvfb and Mesa are installed and a
     * missing context is an environment fault, and skips on macOS and off CI. Does not return normally.
     */
    public static void skipOrFail(String message) {
        skipOrFail(currentOutcome(), message);
    }

    /** {@link #skipOrFail(Outcome, Failure, String, String)} with the outcome for this process. */
    static void skipOrFail(Failure failure, String firstGlfwError, String lastGlfwError) {
        skipOrFail(currentOutcome(), failure, firstGlfwError, lastGlfwError);
    }
}
