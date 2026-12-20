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
package com.hellblazer.luciferase.esvo.app;

import com.hellblazer.luciferase.render.SteppingClock;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The ESVO build and benchmark modes print the time they measured. With a clock that moves 1 ms at every read the
 * printed figures follow from the number of reads between two points and from nothing else (Luciferase-c79fg).
 */
@Timeout(60)
class ESVOModesClockTest {

    private static Locale savedLocale;

    /** The modes print with the default locale, so pin it for the digits these tests match. */
    @BeforeAll
    static void pinLocale() {
        savedLocale = Locale.getDefault();
        Locale.setDefault(Locale.ROOT);
    }

    @AfterAll
    static void restoreLocale() {
        Locale.setDefault(savedLocale);
    }

    private static final long STEP_NS = 1_000_000L;

    @TempDir
    Path dir;

    private ESVOCommandLine.Config buildConfig(Path obj, Path octree) {
        var config = new ESVOCommandLine.Config();
        config.inputFile = obj.toString();
        config.outputFile = octree.toString();
        config.numLevels = 3;
        config.buildContours = false;
        config.maxThreads = 1;
        return config;
    }

    private Path writeObj() throws Exception {
        var obj = dir.resolve("test.obj");
        Files.writeString(obj, """
                v 0.0 0.0 0.0
                v 1.0 0.0 0.0
                v 0.5 1.0 0.0
                f 1 2 3
                """);
        return obj;
    }

    private static String captureStdout(Consumer<Void> run) {
        var previous = System.out;
        var bytes = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(bytes, true, StandardCharsets.UTF_8));
            run.accept(null);
        } finally {
            System.setOut(previous);
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }

    @Test
    void buildModePrintsTheBuildTimeOfTheClock() throws Exception {
        var config = buildConfig(writeObj(), dir.resolve("a.octree"));

        var text = captureStdout(v -> ESVOBuildMode.runBuild(config, new SteppingClock(7 * STEP_NS, 0)));

        assertTrue(text.contains("Build completed in 0.007s"), text);
    }

    @Test
    void benchmarkModePrintsTheWarmupAndPrimaryTimesOfTheClock() throws Exception {
        var octree = dir.resolve("b.octree");
        var buildConfig = buildConfig(writeObj(), octree);
        captureStdout(v -> ESVOBuildMode.runBuild(buildConfig));
        var config = new ESVOCommandLine.Config();
        config.inputFile = octree.toString();
        config.frameWidth = 8;
        config.frameHeight = 8;
        config.framesPerLaunch = 2;
        config.warmupLaunches = 1;
        config.measureFrames = 3;

        var text = captureStdout(v -> ESVOBenchmarkMode.runBenchmark(config, SteppingClock.nanos(STEP_NS)));

        // warmup: the start read, two frames of two reads each, the end read: five steps
        assertTrue(text.contains("Warmup completed in 0.005s"), text);
        // primary: the start read, three frames of four reads (frame start, two in renderFrame, frame end), the end read
        assertTrue(text.contains("3 frames, 192 rays in 0.013s"), text);
    }
}
