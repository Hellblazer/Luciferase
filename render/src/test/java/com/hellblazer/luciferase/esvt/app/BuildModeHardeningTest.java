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
package com.hellblazer.luciferase.esvt.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.esvo.app.ESVOBuildMode;
import com.hellblazer.luciferase.esvo.app.ESVOCommandLine;
import com.hellblazer.luciferase.esvt.builder.ESVTBuilder;
import com.hellblazer.luciferase.render.model.ModelFixtures;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * What the build commands say and what they leave behind (Luciferase-r8jrw): every option a message names is one the
 * parser accepts, the output is written beside its name and moved into place, an out-of-memory error anywhere in the
 * phases is one refusal, and a depth the leaf budget cuts is said on standard error even under {@code -q}.
 */
@Timeout(120)
class BuildModeHardeningTest {

    @TempDir
    Path dir;

    // ------------------------------------------------------------------ the options the messages name (F4)

    private static final Pattern OPTION = Pattern.compile("(?<![\\w/-])(-[a-zA-Z]|--[a-z][a-z-]*)(?:/(--[a-z][a-z-]*))?(?![\\w-])");

    /** Every option token in the text, {@code -g/--grid} giving both. */
    private static Set<String> optionsIn(String text) {
        var out = new LinkedHashSet<String>();
        var m = OPTION.matcher(text);
        while (m.find()) {
            out.add(m.group(1));
            if (m.group(2) != null) {
                out.add(m.group(2));
            }
        }
        return out;
    }

    /** The ESVT parser takes the option: it logs "Unknown option" for one it does not. */
    private static boolean esvtAccepts(String option) {
        var logger = (Logger) org.slf4j.LoggerFactory.getLogger(ESVTCommandLine.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            ESVTCommandLine.parse(new String[] {"build", option, "5"});
            return appender.list.stream().noneMatch(e -> e.getFormattedMessage().contains("Unknown option"));
        } finally {
            logger.detachAppender(appender);
        }
    }

    private static boolean esvoAccepts(String option) {
        try {
            ESVOCommandLine.parseArguments(new String[] {"build", "in.obj", "out.esvo", option, "5"});
            return true;
        } catch (IllegalArgumentException e) {
            // a value the option does not take is another complaint; only its own name is "unknown"
            return !e.getMessage().endsWith("Unknown build option: " + option);
        }
    }

    private String esvtText(Path input, int grid, int depth, int maxLeaves, boolean quiet) throws IOException {
        var config = new ESVTCommandLine.Config();
        config.inputFile = input.toString();
        config.outputFile = dir.resolve("o-" + input.getFileName() + ".esvt").toString();
        config.gridResolution = grid;
        config.maxDepth = depth;
        config.quiet = quiet;
        var bytes = new ByteArrayOutputStream();
        var stream = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        new ESVTBuildMode(config, stream, stream, Clock.system(), maxLeaves).execute();
        return bytes.toString(StandardCharsets.UTF_8);
    }

    private String esvoText(Path input) {
        var config = new ESVOCommandLine.Config();
        config.inputFile = input.toString();
        config.outputFile = dir.resolve("o-" + input.getFileName() + ".esvo").toString();
        config.numLevels = 6;
        var bytes = new ByteArrayOutputStream();
        var stream = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        ESVOBuildMode.build(config, Clock.system(), stream, stream);
        return bytes.toString(StandardCharsets.UTF_8);
    }

    @Test
    void everyOptionABuildMessageNamesIsOneTheParserAccepts() throws Exception {
        var mesh = ModelFixtures.sphere();
        var obj = ModelFixtures.writeObj(dir.resolve("s.obj"), mesh);
        var bad = Files.writeString(dir.resolve("bad.obj"), "v 0 0 0\nv 1 0 0\nv 0 1 0\nf 1 2 9\n");
        var stl = Files.writeString(dir.resolve("x.stl"), "solid x\nendsolid x\n");
        var voxel = Files.write(dir.resolve("v.binvox"), ModelFixtures.binvox(8, 2, List.of(
            new com.hellblazer.luciferase.geometry.Point3i(1, 1, 1))));

        // the text of runs: a success, a depth the budget cuts, each refusal, and the usage text
        var esvt = new ArrayList<String>();
        esvt.add(esvtText(obj, 24, 6, ESVTBuilder.DEFAULT_MAX_LEAVES, false));
        esvt.add(esvtText(obj, 24, 6, 20_000, false));
        esvt.add(esvtText(voxel, 24, 6, ESVTBuilder.DEFAULT_MAX_LEAVES, false));
        esvt.add(esvtText(bad, 24, 6, ESVTBuilder.DEFAULT_MAX_LEAVES, false));
        esvt.add(esvtText(stl, 24, 6, ESVTBuilder.DEFAULT_MAX_LEAVES, false));
        var usage = new ByteArrayOutputStream();
        ESVTCommandLine.printUsage(new PrintStream(usage, true, StandardCharsets.UTF_8));
        esvt.add(usage.toString(StandardCharsets.UTF_8));
        esvt.add(ESVTCommandLine.GRID_OPTION + " " + ESVTCommandLine.DEPTH_OPTION);
        var esvo = new ArrayList<String>();
        esvo.add(esvoText(obj));
        esvo.add(esvoText(voxel));
        esvo.add(esvoText(bad));
        esvo.add(esvoText(stl));

        // the sources too: a literal in a message that a run did not reach. Build code names options through the
        // caller's constants; the shared model code names none.
        var sources = Path.of("src/main/java/com/hellblazer/luciferase");
        var esvtSource = new ArrayList<String>();
        var esvoSource = new ArrayList<String>();
        var sharedSource = new ArrayList<String>();
        for (var f : new String[] {"esvt/app/ESVTBuildMode.java", "esvt/app/ESVTCommandLine.java",
                                   "esvt/builder/ESVTBuilder.java"}) {
            esvtSource.add(stringLiterals(Files.readString(sources.resolve(f))));
        }
        esvoSource.add(stringLiterals(Files.readString(sources.resolve("esvo/app/ESVOBuildMode.java"))));
        try (Stream<Path> s = Files.list(sources.resolve("render/model"))) {
            for (var f : s.filter(p -> p.toString().endsWith(".java")).toList()) {
                sharedSource.add(stringLiterals(Files.readString(f)));
            }
        }

        var checked = 0;
        var wrong = new ArrayList<String>();
        for (var text : esvt) {
            for (var o : optionsIn(text)) {
                checked++;
                if (!esvtAccepts(o)) {
                    wrong.add("ESVT: " + o);
                }
            }
        }
        for (var text : esvtSource) {
            for (var o : optionsIn(text)) {
                checked++;
                if (!esvtAccepts(o)) {
                    wrong.add("ESVT source: " + o);
                }
            }
        }
        for (var text : esvo) {
            for (var o : optionsIn(text)) {
                checked++;
                if (!esvoAccepts(o)) {
                    wrong.add("ESVO: " + o);
                }
            }
        }
        for (var text : esvoSource) {
            for (var o : optionsIn(text)) {
                checked++;
                if (!esvoAccepts(o)) {
                    wrong.add("ESVO source: " + o);
                }
            }
        }
        for (var text : sharedSource) {
            for (var o : optionsIn(text)) {
                wrong.add("model code names an option itself: " + o);
            }
        }
        System.out.printf("OPTION NAMES: %d option tokens in build messages and message literals, %d not accepted%n",
                          checked, wrong.size());
        assertTrue(wrong.isEmpty(), String.join("; ", wrong));
        assertTrue(checked >= 25, "the scan sees the options the messages name: " + checked);
        // the old names are gone from the text a user reads
        for (var text : esvt) {
            assertFalse(text.contains("--grid-resolution") || text.contains("--max-depth"), text);
        }
        // and the oracle itself separates a known option from an invented one
        assertTrue(esvtAccepts("--grid") && esvtAccepts("-d") && !esvtAccepts("--grid-resolution"));
        assertTrue(esvoAccepts("--levels") && !esvoAccepts("--contours") && !esvoAccepts("--grid"));
    }

    /** The contents of the string literals of a source file, joined (comments and javadoc are left out). */
    private static String stringLiterals(String source) {
        var out = new StringBuilder();
        var m = Pattern.compile("\"((?:[^\"\\\\\\n]|\\\\.)*)\"").matcher(source);
        while (m.find()) {
            out.append(m.group(1)).append('\n');
        }
        return out.toString();
    }

    // ------------------------------------------------------------------ a write that fails leaves nothing (F5)

    @Test
    void aFailedWriteLeavesNoFileAndNoTemporaryFileBesideTheOutput() throws Exception {
        var obj = ModelFixtures.writeObj(dir.resolve("s.obj"), ModelFixtures.sphere());
        var out = dir.resolve("out");
        Files.createDirectories(out);
        // the output name is a non-empty directory: the move into place fails after the file was written
        var target = out.resolve("blocked.esvt");
        Files.createDirectories(target);
        Files.writeString(target.resolve("keep"), "x");
        var config = new ESVTCommandLine.Config();
        config.inputFile = obj.toString();
        config.outputFile = target.toString();
        config.gridResolution = 16;
        config.maxDepth = 5;
        var text = new ByteArrayOutputStream();
        var stream = new PrintStream(text, true, StandardCharsets.UTF_8);
        assertEquals(1, new ESVTBuildMode(config, stream, stream, Clock.system(), ESVTBuilder.DEFAULT_MAX_LEAVES)
                         .execute(), text.toString(StandardCharsets.UTF_8));
        try (var files = Files.list(out)) {
            assertEquals(List.of("blocked.esvt"), files.map(p -> p.getFileName().toString()).toList(),
                         "nothing is left beside the output");
        }
        assertEquals("x", Files.readString(target.resolve("keep")), "the thing under the output name is untouched");
    }

    @Test
    void aSuccessfulBuildLeavesTheOutputAndNothingElse() throws Exception {
        var obj = ModelFixtures.writeObj(dir.resolve("s.obj"), ModelFixtures.sphere());
        var out = dir.resolve("made/here");
        var config = new ESVTCommandLine.Config();
        config.inputFile = obj.toString();
        config.outputFile = out.resolve("s.esvt").toString();
        config.gridResolution = 16;
        config.maxDepth = 5;
        var text = new ByteArrayOutputStream();
        var stream = new PrintStream(text, true, StandardCharsets.UTF_8);
        assertEquals(0, new ESVTBuildMode(config, stream, stream, Clock.system(), ESVTBuilder.DEFAULT_MAX_LEAVES)
                         .execute(), text.toString(StandardCharsets.UTF_8));
        try (var files = Files.list(out)) {
            assertEquals(List.of("s.esvt"), files.map(p -> p.getFileName().toString()).toList());
        }
    }

    @Test
    void anEsvoBuildThatFailsDoesNotCreateTheOutputDirectory() throws Exception {
        var out = dir.resolve("never/made");
        for (var name : new String[] {"bad.obj", "x.stl", "absent.obj"}) {
            var in = dir.resolve(name);
            if (name.equals("bad.obj")) {
                Files.writeString(in, "v 0 0 0\nv 1 0 0\nv 0 1 0\nf 1 2 9\n");
            } else if (name.equals("x.stl")) {
                Files.writeString(in, "solid x\nendsolid x\n");
            }
            var config = new ESVOCommandLine.Config();
            config.inputFile = in.toString();
            config.outputFile = out.resolve("o.esvo").toString();
            config.numLevels = 6;
            var text = new ByteArrayOutputStream();
            var stream = new PrintStream(text, true, StandardCharsets.UTF_8);
            assertEquals(1, ESVOBuildMode.build(config, Clock.system(), stream, stream), name);
            assertFalse(Files.exists(dir.resolve("never")), name + ": the output directory was created by a failed build");
        }
        // a success makes it, with the one file in it
        var good = ModelFixtures.writeObj(dir.resolve("g.obj"), ModelFixtures.sphere());
        var config = new ESVOCommandLine.Config();
        config.inputFile = good.toString();
        config.outputFile = out.resolve("o.esvo").toString();
        config.numLevels = 5;
        var stream = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        assertEquals(0, ESVOBuildMode.build(config, Clock.system(), stream, stream));
        try (var files = Files.list(out)) {
            assertEquals(List.of("o.esvo"), files.map(p -> p.getFileName().toString()).toList());
        }
    }

    /** A file the process creates itself, in the same directory: the permissions a plain create gives. */
    private String plainPermissions() throws IOException {
        var plain = Files.writeString(dir.resolve("plain-" + System.identityHashCode(this) + ".txt"), "x");
        try {
            return PosixFilePermissions.toString(Files.getPosixFilePermissions(plain));
        } finally {
            Files.delete(plain);
        }
    }

    @Test
    void theOutputsOfAllThreeCommandsHaveThePermissionsAPlainCreateWouldGive() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(
            java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix"), "POSIX only");
        var want = plainPermissions();
        // under a umask of 077 a plain create is 0600 too and the check could not tell the two apart
        org.junit.jupiter.api.Assumptions.assumeFalse(want.equals("rw-------"), "umask 077: nothing to tell apart");
        var obj = ModelFixtures.writeObj(dir.resolve("s.obj"), ModelFixtures.sphere());
        var esvt = dir.resolve("p.esvt");
        var config = new ESVTCommandLine.Config();
        config.inputFile = obj.toString();
        config.outputFile = esvt.toString();
        config.gridResolution = 16;
        config.maxDepth = 5;
        var sink = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        assertEquals(0, new ESVTBuildMode(config, sink, sink, Clock.system(), ESVTBuilder.DEFAULT_MAX_LEAVES).execute());
        assertEquals(want, PosixFilePermissions.toString(Files.getPosixFilePermissions(esvt)), "esvt build");

        var optimized = dir.resolve("p-opt.esvt");
        var oc = new ESVTCommandLine.Config();
        oc.inputFile = esvt.toString();
        oc.outputFile = optimized.toString();
        assertEquals(0, new ESVTOptimizeMode(oc, sink).execute());
        assertEquals(want, PosixFilePermissions.toString(Files.getPosixFilePermissions(optimized)), "esvt optimize");

        var esvo = dir.resolve("p.esvo");
        var vc = new ESVOCommandLine.Config();
        vc.inputFile = obj.toString();
        vc.outputFile = esvo.toString();
        vc.numLevels = 5;
        assertEquals(0, ESVOBuildMode.build(vc, Clock.system(), sink, sink));
        assertEquals(want, PosixFilePermissions.toString(Files.getPosixFilePermissions(esvo)), "esvo build");
        // and nothing else is left in the directory by the three writes
        try (var files = Files.list(dir)) {
            assertTrue(files.noneMatch(p -> p.getFileName().toString().endsWith(".tmp")));
        }
    }

    @Test
    void optimizeWritesThroughATempFileAndIsOneRefusalOnOutOfMemory() throws Exception {
        var obj = ModelFixtures.writeObj(dir.resolve("s.obj"), ModelFixtures.sphere());
        var input = dir.resolve("in.esvt");
        var bc = new ESVTCommandLine.Config();
        bc.inputFile = obj.toString();
        bc.outputFile = input.toString();
        bc.gridResolution = 16;
        bc.maxDepth = 5;
        var sink = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        assertEquals(0, new ESVTBuildMode(bc, sink, sink, Clock.system(), ESVTBuilder.DEFAULT_MAX_LEAVES).execute());

        // the output name is a non-empty directory: the move fails after the file was written, and nothing is left
        var out = dir.resolve("opt");
        var target = out.resolve("blocked.esvt");
        Files.createDirectories(target);
        Files.writeString(target.resolve("keep"), "x");
        var config = new ESVTCommandLine.Config();
        config.inputFile = input.toString();
        config.outputFile = target.toString();
        assertEquals(1, new ESVTOptimizeMode(config, sink).execute());
        try (var files = Files.list(out)) {
            assertEquals(List.of("blocked.esvt"), files.map(p -> p.getFileName().toString()).toList());
        }

        // out of memory in any phase: exit 1 and a message, no output
        for (var phase : new String[] {"Loading ESVT File", "Configuring Optimization Pipeline", "Running Optimization"}) {
            var oc = new ESVTCommandLine.Config();
            oc.inputFile = input.toString();
            oc.outputFile = dir.resolve("oom.esvt").toString();
            var exploding = new Exploding(phase);
            assertEquals(1, new ESVTOptimizeMode(oc, exploding).execute(), phase);
            assertTrue(exploding.printed().contains("Out of memory"), phase + ": " + exploding.printed());
            assertFalse(Files.exists(dir.resolve("oom.esvt")), phase);
        }
    }

    @Test
    void theBuilderRefusesADepthTheTetreeDoesNotHave() {
        var voxels = List.of(new com.hellblazer.luciferase.geometry.Point3i(1, 1, 1));
        for (int depth : new int[] {0, ESVTBuilder.MAX_DEPTH + 1, 100}) {
            var e = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                                                                  () -> new ESVTBuilder().buildFromVoxels(voxels, depth, 4));
            assertTrue(e.getMessage().contains("between 1 and 21"), e.getMessage());
        }
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
            () -> new ESVTBuilder().deepestDepthWithinBudget(voxels, ESVTBuilder.MAX_DEPTH + 1, 4));
        assertEquals(21, ESVTBuilder.MAX_DEPTH);
    }

    // ------------------------------------------------------------------ one out-of-memory catch (F6)

    /** A stream that throws OutOfMemoryError when it prints a line holding {@code trigger}. */
    private static final class Exploding extends PrintStream {
        private final String trigger;
        private final ByteArrayOutputStream sink;

        Exploding(String trigger) {
            this(trigger, new ByteArrayOutputStream());
        }

        private Exploding(String trigger, ByteArrayOutputStream sink) {
            super(sink, true, StandardCharsets.UTF_8);
            this.trigger = trigger;
            this.sink = sink;
        }

        String printed() {
            return sink.toString(StandardCharsets.UTF_8);
        }

        @Override
        public void println(String s) {
            if (s != null && s.contains(trigger)) {
                throw new OutOfMemoryError("test: " + trigger);
            }
            super.println(s);
        }
    }

    @Test
    void anOutOfMemoryErrorInAnyEsvtPhaseIsOneRefusalThatNamesTheOptions() throws Exception {
        var obj = ModelFixtures.writeObj(dir.resolve("s.obj"), ModelFixtures.sphere());
        // the load phase (the old catch covered only the builder), configuration, the voxel build and the save
        for (var phase : new String[] {"Loading input data", "Configuring builder", "Building ESVT structure", "Saving ESVT file"}) {
            var config = new ESVTCommandLine.Config();
            config.inputFile = obj.toString();
            config.outputFile = dir.resolve("o.esvt").toString();
            config.gridResolution = 16;
            config.maxDepth = 5;
            var err = new ByteArrayOutputStream();
            var out = new Exploding(phase);
            int exit = new ESVTBuildMode(config, out, new PrintStream(err, true, StandardCharsets.UTF_8),
                                         Clock.system(), ESVTBuilder.DEFAULT_MAX_LEAVES).execute();
            var text = out.printed(); // the ESVT mode prints its errors to the stream it was given
            assertEquals(1, exit, phase + ": " + text);
            assertTrue(text.contains("Out of memory") && text.contains("-g/--grid") && text.contains("-d/--depth"),
                       phase + ": " + text);
            assertFalse(Files.exists(dir.resolve("o.esvt")), phase + ": no output");
        }
    }

    @Test
    void anOutOfMemoryErrorInAnyEsvoPhaseIsOneRefusalThatNamesTheOption() throws Exception {
        var obj = ModelFixtures.writeObj(dir.resolve("s.obj"), ModelFixtures.sphere());
        for (var phase : new String[] {"Phase 1: Loading model...", "Phase 2: Configuring builder...",
                                       "Phase 3: Building octree..."}) {
            var config = new ESVOCommandLine.Config();
            config.inputFile = obj.toString();
            config.outputFile = dir.resolve("o.esvo").toString();
            config.numLevels = 5;
            var err = new ByteArrayOutputStream();
            int exit = ESVOBuildMode.build(config, Clock.system(), new Exploding(phase),
                                           new PrintStream(err, true, StandardCharsets.UTF_8));
            var text = err.toString(StandardCharsets.UTF_8);
            assertEquals(1, exit, phase + ": " + text);
            assertTrue(text.contains("out of memory") && text.contains("--levels"), phase + ": " + text);
            assertFalse(Files.exists(dir.resolve("o.esvo")), phase + ": no output");
        }
    }

    // ------------------------------------------------------------------ the leaf budget notice (S1)

    @Test
    void aDepthTheLeafBudgetCutsIsSaidOnStandardErrorEvenWhenQuiet() throws Exception {
        var obj = ModelFixtures.writeObj(dir.resolve("s.obj"), ModelFixtures.sphere());
        var config = new ESVTCommandLine.Config();
        config.inputFile = obj.toString();
        config.outputFile = dir.resolve("cut.esvt").toString();
        config.gridResolution = 24;
        config.maxDepth = 8;
        config.quiet = true;
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        int exit = new ESVTBuildMode(config, new PrintStream(out, true, StandardCharsets.UTF_8),
                                     new PrintStream(err, true, StandardCharsets.UTF_8), Clock.system(), 100_000)
                       .execute();
        var text = err.toString(StandardCharsets.UTF_8);
        assertEquals(0, exit, text + out);
        assertTrue(text.contains("-d/--depth 8 needs more than 100000 leaf") && text.contains("grid 24")
                   && text.contains("built at depth") && text.contains("-g/--grid"), text);
        assertFalse(out.toString(StandardCharsets.UTF_8).contains("built at depth"),
                    "the notice is on standard error, not mixed into the quiet output");
        // the depth it built at is the deepest the budget holds, and the tree is within it
        var data = deserialize(dir.resolve("cut.esvt"));
        assertTrue(data.leafCount() <= 100_000 && data.leafCount() > 0, "" + data.leafCount());
        int built = Integer.parseInt(text.replaceAll("(?s).*built at depth (\\d+).*", "$1"));
        assertTrue(built < 8 && built >= 1, text);
        // one more level would not have fit
        assertTrue(new ESVTBuilder(ESVTBuilder.NO_CONTOURS, Integer.MAX_VALUE).deepestDepthWithinBudget(
                       com.hellblazer.luciferase.render.model.ModelLoader.load(obj, 24, "-g/--grid").model().voxels(),
                       built + 1, 24) >= built + 1, "the deeper tree exists");
        var tooMany = new ESVTBuilder(ESVTBuilder.NO_CONTOURS, 100_000);
        var voxels = com.hellblazer.luciferase.render.model.ModelLoader.load(obj, 24, "-g/--grid").model().voxels();
        org.junit.jupiter.api.Assertions.assertThrows(ESVTBuilder.TreeTooLargeException.class,
                                                      () -> tooMany.buildFromVoxels(voxels, built + 1, 24));
    }

    private static com.hellblazer.luciferase.esvt.core.ESVTData deserialize(Path file) throws IOException {
        try (var in = new com.hellblazer.luciferase.esvt.io.ESVTDeserializer()) {
            return in.deserialize(file);
        }
    }
}
