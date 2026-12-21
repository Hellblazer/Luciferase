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

import com.hellblazer.luciferase.esvt.builder.ContourFixtures;
import com.hellblazer.luciferase.esvt.builder.ESVTBuilder;
import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.core.ESVTNodeUnified;
import com.hellblazer.luciferase.esvt.io.ESVTSerializer;
import com.hellblazer.luciferase.esvt.optimization.ESVTLineMeasure;
import com.hellblazer.luciferase.esvt.optimization.ESVTOptimizationPipeline;
import com.hellblazer.luciferase.sparse.optimization.Optimizer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the optimize command prints (Luciferase-r8jrw): only measured figures, and a plain line when the layout was
 * left as it is or a stage failed.
 */
class ESVTOptimizeModeReportTest {

    private static ESVTData sphere;

    @TempDir
    Path dir;

    @BeforeAll
    static void build() {
        sphere = new ESVTBuilder().buildFromVoxels(ContourFixtures.sphere(32, 32, 32, 14f), 5, 64);
    }

    private static final class Throwing implements Optimizer<ESVTData> {
        @Override
        public ESVTData optimize(ESVTData input) {
            throw new IllegalStateException("stage broke");
        }
    }

    /** The command with one more stage: one that throws. */
    private static final class WithAFailingStage extends ESVTOptimizeMode {
        WithAFailingStage(ESVTCommandLine.Config config, PrintStream out) {
            super(config, out);
        }

        @Override
        protected ESVTOptimizationPipeline configurePipeline() {
            var pipeline = super.configurePipeline();
            pipeline.addOptimizer(new Throwing());
            return pipeline;
        }
    }

    private String run(ESVTData data, boolean failingStage) throws Exception {
        var input = dir.resolve("in.esvt");
        var output = dir.resolve("out.esvt");
        try (var serializer = new ESVTSerializer()) {
            serializer.serialize(data, input);
        }
        var config = new ESVTCommandLine.Config();
        config.inputFile = input.toString();
        config.outputFile = output.toString();
        var bytes = new ByteArrayOutputStream();
        var out = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        int code = failingStage ? new WithAFailingStage(config, out).execute() : new ESVTOptimizeMode(config, out).execute();
        var text = bytes.toString(StandardCharsets.UTF_8);
        // A run in which a stage failed exits 1 (and still writes the file); any other run exits 0
        assertEquals(failingStage ? 1 : 0, code, text);
        return text;
    }

    @Test
    void theOutputHoldsMeasuredFiguresAndNoVerdict() throws Exception {
        var text = run(sphere, false);

        var lower = text.toLowerCase();
        for (var invented : new String[] { "improvement", "assessment", "cache efficiency", "spatial locality",
                                           "tet type locality", "fragmentation", "max passes", "overall" }) {
            assertFalse(lower.contains(invented), "the output says '" + invented + "':\n" + text);
        }
        // Each stage says what it did to the layout
        assertTrue(text.contains("ESVTMemoryOptimizer") && text.contains("layout changed"), text);
        assertTrue(text.contains("ESVTBandwidthOptimizer")
                   && text.contains("layout left as it is: this stage does not reorder nodes"), text);
        // The figures are the ones ESVTLineMeasure gives for the file read and the file written
        var before = ESVTLineMeasure.measure(sphere);
        assertTrue(text.contains(String.format("%.3f over all %d rays", before.nodeLinesPerRay(), before.rays())), text);
        var after = ESVTLineMeasure.measure(ESVTOptimizationPipeline.createDefaultPipeline().optimize(sphere)
                                                                    .optimizedData());
        assertTrue(text.contains(String.format("%.3f over all %d rays", after.nodeLinesPerRay(), after.rays())),
                   "the written file's figure:\n" + text);
        assertTrue(before.nodeLinesPerRay() != after.nodeLinesPerRay(), "the two figures differ, or this proves nothing");
        assertTrue(text.contains("Sibling blocks across a 64 byte line: 576"), text);
        assertFalse(text.contains("The layout was left as it is"), text);
    }

    @Test
    void aFileThatIsNotATreeIsSaidToBeLeftAsItIs() throws Exception {
        var nodes = new ESVTNodeUnified[10];
        for (int i = 0; i < nodes.length; i++) {
            nodes[i] = new ESVTNodeUnified((byte) (i % 6));
            nodes[i].setChildMask(0xFF);
            nodes[i].setChildPtr(1);
        }
        var data = new ESVTData(nodes, new int[0], new int[0], 0, 4, 5, 5, 0, null);

        var text = run(data, false);

        assertTrue(text.contains("layout left as it is: the pointers do not form a tree"), text);
        assertTrue(text.contains("The layout was left as it is: ESVTCoalescingOptimizer: the pointers do not form a tree; "
                                 + "ESVTMemoryOptimizer: the pointers do not form a tree."), text);
        assertTrue(text.contains("Pointers form a tree: no"), text);
        assertFalse(text.toLowerCase().contains("improvement"), text);
    }

    @Test
    void aStageThatThrowsIsShownWithItsError() throws Exception {
        var text = run(sphere, true);

        assertTrue(text.contains("Throwing") && text.contains("FAILED, its input went on unchanged: "
                                                              + "IllegalStateException: stage broke"), text);
        assertTrue(text.contains("Stage Throwing failed: IllegalStateException: stage broke; the layout went on "
                                 + "without it."), text);
        assertTrue(text.contains("ESVTMemoryOptimizer") && text.contains("layout changed"), "the other stages ran:\n" + text);
        // run() asserted exit code 1; the failure is also named in the output and the file is still written
        assertTrue(text.contains("1 optimization stage(s) failed: [Throwing]"), text);
        assertTrue(java.nio.file.Files.exists(dir.resolve("out.esvt")), "the output file is written");
    }

    private ESVTData optimizeWith(String... args) throws Exception {
        var input = dir.resolve("lay-in.esvt");
        var output = dir.resolve("lay-out.esvt");
        try (var serializer = new ESVTSerializer()) {
            serializer.serialize(sphere, input);
        }
        var all = new java.util.ArrayList<String>(java.util.List.of("optimize", "-i", input.toString(), "-o",
                                                                   output.toString(), "-q"));
        all.addAll(java.util.List.of(args));
        var config = ESVTCommandLine.parse(all.toArray(String[]::new));
        assertTrue(config.getValidationErrors().isEmpty(), config.getValidationErrors().toString());
        var bytes = new ByteArrayOutputStream();
        assertEquals(0, new ESVTOptimizeMode(config, new PrintStream(bytes, true, StandardCharsets.UTF_8)).execute(),
                     bytes.toString(StandardCharsets.UTF_8));
        try (var in = new com.hellblazer.luciferase.esvt.io.ESVTDeserializer()) {
            return in.deserialize(output);
        }
    }

    /** The owner's decision of 2026-12-20: the optimize command ends depth first unless asked for breadth first. */
    @Test
    void theCommandWritesADepthFirstLayoutByDefaultAndBreadthFirstOnRequest() throws Exception {
        var depthFirst = com.hellblazer.luciferase.esvt.optimization.ESVTLayout.relayout(
            sphere, com.hellblazer.luciferase.esvt.optimization.ESVTLayout.Order.DEPTH_FIRST, 8);
        var breadthFirst = com.hellblazer.luciferase.esvt.optimization.ESVTLayout.relayout(
            sphere, com.hellblazer.luciferase.esvt.optimization.ESVTLayout.Order.BREADTH_FIRST, 8);
        assertFalse(com.hellblazer.luciferase.esvt.optimization.ESVTLayout.sameLayout(depthFirst, breadthFirst),
                    "the two layouts differ on this tree, or this proves nothing");

        assertTrue(com.hellblazer.luciferase.esvt.optimization.ESVTLayout.sameLayout(depthFirst, optimizeWith()),
                   "default: depth first");
        assertTrue(com.hellblazer.luciferase.esvt.optimization.ESVTLayout.sameLayout(depthFirst,
                                                                                    optimizeWith("--layout", "depth-first")));
        assertTrue(com.hellblazer.luciferase.esvt.optimization.ESVTLayout.sameLayout(breadthFirst,
                                                                                    optimizeWith("--layout", "breadth-first")),
                   "--layout breadth-first: breadth first");
    }

    @Test
    void aLayoutOptionWithoutAUsableValueIsAConfigurationError() {
        var config = ESVTCommandLine.parse(new String[] { "optimize", "-i", "x", "--layout", "sideways" });
        assertTrue(config.getValidationErrors().stream().anyMatch(e -> e.contains("--layout takes depth-first or breadth-first")),
                   config.getValidationErrors().toString());
    }
}
