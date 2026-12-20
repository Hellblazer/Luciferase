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

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.lwjgl.glfw.GLFWErrorCallback;
import org.lwjgl.opengl.GL;
import org.lwjgl.system.Platform;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.opengl.GL11.GL_RENDERER;
import static org.lwjgl.opengl.GL11.GL_VENDOR;
import static org.lwjgl.opengl.GL11.GL_VERSION;
import static org.lwjgl.opengl.GL11.glGetString;
import static org.lwjgl.system.MemoryUtil.NULL;

/**
 * Base for headless OpenGL 4.3 compute tests that run under a real GL context.
 *
 * <p><b>Why this exists (Luciferase-ai9tw):</b> the GL compute renderers (ComputeShaderRenderer,
 * ESVTComputeRenderer, OctreeGPUMemory, ESVTGPUMemory) need an OpenGL 4.3 context (compute shaders +
 * SSBOs) that this project's dev machines (Apple Silicon, capped at OpenGL 4.1) cannot provide. CI's
 * {@code mesa-software-test} job (gpu-shader-validation.yml) provides a software GL 4.5 context via
 * Mesa llvmpipe ({@code LIBGL_ALWAYS_SOFTWARE=1}, {@code MESA_GL_VERSION_OVERRIDE=4.5}, xvfb), so
 * these tests are the way to actually CI-verify the GL compute paths instead of shipping them
 * review-only.</p>
 *
 * <p>Tests extend this class and run their GL work inside {@link #runWithGLContext(GLTestBody)},
 * which creates a hidden GL 4.3 window, makes its context current on the calling thread, runs the
 * body, and tears everything down — all on one thread, mirroring the proven single-method pattern in
 * {@code ESVTGPUIntegrationTest} (a cross-method static context risks running on a different JUnit
 * thread than the one it was made current on). If no GL 4.3 context can be created the body is skipped
 * via {@link org.junit.jupiter.api.Assumptions} on macOS (capped at GL 4.1) and off CI (a developer machine may have no
 * display), and fails with the GLFW error text on CI on any other platform, where xvfb and Mesa are
 * installed and a missing context is an environment fault (Luciferase-8znoq.82; see
 * {@link GLInitFailurePolicy}).</p>
 *
 * <p><b>Context limit per JVM (Luciferase-8znoq.87):</b> a process that cycles {@code glfwInit},
 * {@code glfwCreateWindow} and {@code glfwTerminate} under Xvfb and Mesa llvmpipe gets about 190 to 200
 * windows. After that every {@code glfwCreateWindow} fails with "GLX: No GLXFBConfigs returned" and the
 * process never recovers. {@link #countContext} fails a JVM at {@link #MAX_CONTEXTS_PER_PROCESS} so that
 * a test class that loops contexts says so instead of looking like an environment fault. The guard counts
 * only calls of {@link #runWithGLContext}; a test that calls {@code glfwInit} itself, as
 * {@code ESVTGPUIntegrationTest} does, is not counted. The cause is not located. Measurements:</p>
 * <ul>
 *   <li>2026-12-18, CI probe (LWJGL, GitHub runner, Mesa 26.2.4, run 50330651555 of scratch branch
 *       scratch/8znoq.82-xvfb-noreset): two JVMs, 800 cycles each, one {@code xvfb-run -a} display, with and
 *       without {@code -noreset}: exactly 200 windows per JVM, then every window fails. One JVM alone, 300
 *       cycles: 200, then 100 failures.</li>
 *   <li>2026-12-20, plain C program with libglfw3 and Mesa 25.2.8 llvmpipe from Ubuntu 24.04 (arm64, in a
 *       container), cycle = {@code glfwInit}, hidden window with a 4.3 core hint, {@code glfwMakeContextCurrent},
 *       {@code glfwDestroyWindow}, {@code glfwTerminate}: 189 windows in 300 cycles, firstFail = cycle 189,
 *       the same with {@code -noreset}, without making the context current, and with default window
 *       hints. File descriptors (4), mappings (146), threads (1), SysV shm segments (0) and RSS (about
 *       94 MB) stay flat across the 300 cycles. {@code LIBGL_DEBUG=verbose} prints nothing at the failure
 *       beyond the two GLFW errors.</li>
 *   <li>Same program, one {@code glfwInit} and 300 windows created and destroyed under it: 300 of 300.</li>
 *   <li>Three sequential processes of 150 cycles on one X server: 150 of 150 each.</li>
 *   <li>Xlib {@code XOpenDisplay}, {@code glXGetFBConfigs}, {@code XCloseDisplay}, 400 cycles, no GLFW:
 *       400 of 400.</li>
 *   <li>Raw GLX without GLFW, {@code XOpenDisplay}, {@code glXChooseFBConfig}, context, pbuffer, destroy,
 *       {@code XCloseDisplay}, 400 cycles with {@code libGL} linked and never unloaded: 400 of 400 for a
 *       legacy {@code glXCreateNewContext}, for a 4.3 core {@code glXCreateContextAttribsARB} context, and
 *       for the same with {@code glXMakeContextCurrent}.</li>
 * </ul>
 * <p>So the count is per process and per init cycle, it is not an X server or Xlib limit, and raw GLX
 * cycles do not hit it. The main remaining suspect is the {@code dlopen} and {@code dlclose} of
 * {@code libGL} that GLFW's init and terminate do; GLFW's init also does other X and input setup that the
 * raw-GLX probe lacks. Neither was tested, nor was the 189 against 200 difference (other GLFW and Mesa
 * versions, a different loop body). Commands (the container image was ubuntu:24.04 with xvfb, xauth, libglfw3-dev,
 * libx11-dev, libgl-dev, libgl1-mesa-dri, libglx-mesa0, gcc): {@code export LIBGL_ALWAYS_SOFTWARE=1
 * MESA_GL_VERSION_OVERRIDE=4.5}, then {@code xvfb-run -a -s "-screen 0 1280x1024x24 -noreset" ./probe 300}
 * for the GLFW loop and {@code ./rawglx 400 <0|1|2>} for the raw GLX loop.</p>
 *
 * <p>The class is {@code @Tag("gl-software")} so the mesa job can select it with
 * {@code -Dgroups=gl-software}. It also carries {@code @EnabledIfEnvironmentVariable(RUN_GPU_TESTS=true)},
 * but that annotation is not {@code @Inherited}, so it applies to this abstract class only, which has
 * no tests: the subclasses run wherever the render suite runs, including the {@code test-other-modules}
 * job of maven.yml (which does not set {@code RUN_GPU_TESTS}), under xvfb and Mesa software GL.</p>
 *
 * @author hal.hildebrand
 */
@Tag("gl-software")
@EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true",
        disabledReason = "GL 4.3 compute context required — run under the mesa-software-test CI job "
                + "(LIBGL_ALWAYS_SOFTWARE=1, MESA_GL_VERSION_OVERRIDE=4.5) or RUN_GPU_TESTS=true on GL-4.3 hardware")
public abstract class GLComputeTestSupport {

    /** Contexts any one JVM may create: well under the roughly 190 to 200 where glfwCreateWindow stops working. */
    static final int MAX_CONTEXTS_PER_PROCESS = 150;

    private static final AtomicInteger CONTEXTS_CREATED = new AtomicInteger();

    /**
     * Count one more context against {@code limit} and fail, naming the per-process limit, when the count
     * passes it. A JVM that creates too many contexts would otherwise see every later
     * {@code glfwCreateWindow} fail with "GLX: No GLXFBConfigs returned", which looks like an environment
     * fault (Luciferase-8znoq.87).
     */
    static void countContext(AtomicInteger counter, int limit) {
        var count = counter.incrementAndGet();
        if (count > limit) {
            throw new AssertionError("GL context " + count + " in this JVM passes the per-process limit of " + limit
                                     + " glfwInit/glfwTerminate cycles: under Xvfb and Mesa llvmpipe glfwCreateWindow"
                                     + " stops working after about 190 to 200 (see the GLComputeTestSupport javadoc)."
                                     + " Create the windows under one glfwInit or split the test class across forks.");
        }
    }

    /** A unit of test work that runs with a current OpenGL 4.3 context. */
    @FunctionalInterface
    protected interface GLTestBody {
        void run() throws Exception;
    }

    /**
     * Create a hidden OpenGL 4.3 context, run {@code body} with it current on this thread, then
     * destroy it. When a GL 4.3 context is unavailable the test is skipped, or failed on CI off macOS.
     */
    protected void runWithGLContext(GLTestBody body) throws Exception {
        countContext(CONTEXTS_CREATED, MAX_CONTEXTS_PER_PROCESS);
        // Both the first and the last GLFW error are kept: the first names the cause of a failed
        // window, later ones are often consequences (Luciferase-8znoq.87).
        var firstError = new AtomicReference<String>();
        var lastError = new AtomicReference<String>();
        GLFWErrorCallback errorCallback = GLFWErrorCallback.create((code, description) -> {
            var text = "GLFW error 0x" + Integer.toHexString(code) + ": " + GLFWErrorCallback.getDescription(description);
            firstError.compareAndSet(null, text);
            lastError.set(text);
            System.err.println(text);
        });
        glfwSetErrorCallback(errorCallback);

        boolean glfwInitialized = false;
        long window = NULL;
        try {
            if (!glfwInit()) {
                GLInitFailurePolicy.skipOrFail(GLInitFailurePolicy.Failure.INIT, firstError.get(), lastError.get());
                return;
            }
            glfwInitialized = true;

            glfwDefaultWindowHints();
            glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
            glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR, 4);
            glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR, 3);
            glfwWindowHint(GLFW_OPENGL_PROFILE, GLFW_OPENGL_CORE_PROFILE);
            if (Platform.get() == Platform.MACOSX) {
                glfwWindowHint(GLFW_OPENGL_FORWARD_COMPAT, GLFW_TRUE);
            }

            window = glfwCreateWindow(64, 64, "gl-compute-test", NULL, NULL);
            if (window == NULL) {
                // macOS caps at GL 4.1; compute shaders need 4.3.
                GLInitFailurePolicy.skipOrFail(GLInitFailurePolicy.Failure.WINDOW, firstError.get(), lastError.get());
                return;
            }

            glfwMakeContextCurrent(window);
            GL.createCapabilities();
            System.out.printf("GL context: vendor=%s renderer=%s version=%s%n",
                    glGetString(GL_VENDOR), glGetString(GL_RENDERER), glGetString(GL_VERSION));

            body.run();
        } finally {
            if (window != NULL) {
                glfwMakeContextCurrent(NULL);
                glfwDestroyWindow(window);
            }
            if (glfwInitialized) {
                glfwTerminate();
            }
            glfwSetErrorCallback(null);
            errorCallback.free();
        }
    }
}
