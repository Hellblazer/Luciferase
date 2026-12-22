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
package com.hellblazer.luciferase.esvt.app;

import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.core.ESVTNodeUnified;
import com.hellblazer.luciferase.esvt.io.ESVTSerializer;
import com.hellblazer.luciferase.render.SteppingClock;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The ESVT command-line modes print the elapsed time they measured. With a clock that moves 7 ms at every read, two
 * adjacent reads differ by exactly 7 ms, so each printed figure is fixed by the injected clock and by nothing else
 * (Luciferase-c79fg).
 */
@Timeout(60)
class ESVTModesClockTest {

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

    private static final long STEP_NS = 7_000_000L;

    @TempDir
    Path dir;

    private ESVTCommandLine.Config config(Path input, Path output) {
        var config = new ESVTCommandLine.Config();
        config.inputFile = input.toString();
        config.outputFile = output == null ? null : output.toString();
        config.gridResolution = 64;
        config.maxDepth = 4;
        return config;
    }

    private Path buildEsvtFile() throws Exception {
        var obj = dir.resolve("in.obj");
        Files.writeString(obj, "v 0 0 0\nv 1 0 0\nv 0 1 0\nf 1 2 3\n");
        var esvt = dir.resolve("data.esvt");
        var quiet = config(obj, esvt);
        quiet.quiet = true;
        assertEquals(0, new ESVTBuildMode(quiet, new PrintStream(new ByteArrayOutputStream())).execute());
        return esvt;
    }

    /** A one-node tree that a ray can traverse (the build mode's placeholder has dangling child pointers). */
    private Path traversableEsvtFile() throws Exception {
        var root = new ESVTNodeUnified(ESVTNodeUnified.CUBE_ROOT_TYPE);
        var data = new ESVTData(new ESVTNodeUnified[] {root}, new int[0], new int[0], ESVTNodeUnified.CUBE_ROOT_TYPE, 1, 1, 0, 8, null);
        var file = dir.resolve("tiny.esvt");
        new ESVTSerializer().serialize(data, file);
        return file;
    }

    private static String capture(java.util.function.Function<PrintStream, Integer> run, int expectedExit) {
        var bytes = new ByteArrayOutputStream();
        var out = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        assertEquals(expectedExit, run.apply(out));
        return bytes.toString(StandardCharsets.UTF_8);
    }

    @Test
    void buildModeReportsBuildAndSaveTimeFromTheClock() throws Exception {
        var obj = dir.resolve("in.obj");
        Files.writeString(obj, "v 0 0 0\nv 1 0 0\nv 0 1 0\nf 1 2 3\n");
        var config = config(obj, dir.resolve("out.esvt"));

        var text = capture(out -> new ESVTBuildMode(config, out, SteppingClock.nanos(STEP_NS)).execute(), 0);

        assertTrue(text.contains("Build completed in 7.00 ms"), text);
        assertTrue(text.contains("Save time: 7.00 ms"), text);
        assertTrue(text.contains("Build time:      7.00 ms"), text);
    }

    @Test
    void inspectModeReportsLoadTimeFromTheClock() throws Exception {
        var file = buildEsvtFile();
        var config = config(file, null);

        var text = capture(out -> new ESVTInspectMode(config, out, SteppingClock.nanos(STEP_NS)).execute(), 0);

        assertTrue(text.contains("Load time:       7.00 ms"), text);
    }

    @Test
    void benchmarkModeReportsLoadWarmupAndPerIterationTimesFromTheClock() throws Exception {
        var file = traversableEsvtFile();
        var config = config(file, null);
        config.warmupIterations = 1;
        config.benchmarkIterations = 3;
        config.numRays = 50;

        var text = capture(out -> new ESVTBenchmarkMode(config, out, SteppingClock.nanos(STEP_NS)).execute(), 0);

        assertTrue(text.contains("Load time: 7.00 ms"), text);
        assertTrue(text.contains("Warmup complete: 7.00 ms"), text);
        assertTrue(text.contains("Min time:       7.00 ms"), text);
        assertTrue(text.contains("Max time:       7.00 ms"), text);
    }

    @Test
    void optimizeModeReportsLoadTimeFromTheClock() throws Exception {
        var file = buildEsvtFile();
        var config = config(file, dir.resolve("optimized.esvt"));

        var text = capture(out -> new ESVTOptimizeMode(config, out, SteppingClock.nanos(STEP_NS)).execute(), 0);

        assertTrue(text.contains("Load time:     7.00 ms"), text);
        assertTrue(Files.exists(dir.resolve("optimized.esvt")), "the optimized file is written");
    }

    @Test
    void interactiveModeReportsLoadTimeAndQuickBenchmarkFromTheClock() throws Exception {
        var file = traversableEsvtFile();
        var config = config(file, null);
        var previousIn = System.in;
        try {
            System.setIn(new ByteArrayInputStream("s\nq\n".getBytes(StandardCharsets.UTF_8)));

            var text = capture(out -> new ESVTInteractiveMode(config, out, SteppingClock.nanos(STEP_NS)).execute(), 0);

            assertTrue(text.contains("Load time: 7.00 ms"), text);
            assertTrue(text.contains("Time:          7.00 ms"), text);
        } finally {
            System.setIn(previousIn);
        }
    }
    /**
     * The benchmark's console lines and CSV report, ten comma-separated fields a row, have a decimal point under any
     * default locale.
     */
    @Test
    void benchmarkReportUsesADecimalPointUnderACommaLocale() throws Exception {
        var file = traversableEsvtFile();
        var config = config(file, null);
        config.warmupIterations = 1;
        config.benchmarkIterations = 3;
        config.numRays = 50;
        var report = java.nio.file.Files.createTempFile("esvt-benchmark", ".csv");
        config.reportFile = report.toString();

        var previous = java.util.Locale.getDefault();
        try {
            java.util.Locale.setDefault(java.util.Locale.GERMANY);
            var text = capture(out -> new ESVTBenchmarkMode(config, out, SteppingClock.nanos(STEP_NS)).execute(), 0);
            assertTrue(text.contains("Load time: 7.00 ms"), text);
            assertTrue(text.contains("Min time:       7.00 ms"), text);
            assertFalse(text.matches("(?s).*\\d,\\d.*"), "a decimal comma on the console: " + text);

            var lines = java.nio.file.Files.readAllLines(report);
            assertTrue(lines.size() > 1, "no data rows: " + lines);
            for (var line : lines.subList(1, lines.size())) {
                var fields = line.split(",");
                assertEquals(10, fields.length, line);
                assertTrue(fields[4].matches("[01]\\.\\d{4}"), line);
                assertEquals("7.00", fields[7], line);
                assertEquals("7.00", fields[8], line);
                assertEquals("0.00", fields[9], line);
            }
        } finally {
            java.util.Locale.setDefault(previous);
            java.nio.file.Files.delete(report);
        }
    }
}
