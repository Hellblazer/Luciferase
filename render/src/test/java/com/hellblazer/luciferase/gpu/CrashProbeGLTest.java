package com.hellblazer.luciferase.gpu;

import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

/** SCRATCH (Luciferase-8znoq.81): aborts the forked JVM to prove crash evidence is uploaded. Reverted. */
class CrashProbeGLTest {
    @Test
    void crashTheForkedJvm() {
        MemoryUtil.memPutInt(0L, 0);
    }
}
