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

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.io.ESVTDeserializer;
import com.hellblazer.luciferase.esvt.io.ESVTSerializer;
import com.hellblazer.luciferase.esvt.io.ESVTCompressedSerializer;
import com.hellblazer.luciferase.esvt.optimization.*;
import com.hellblazer.luciferase.sparse.optimization.OptimizationStep;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Optimize mode for running the ESVT optimization pipeline.
 *
 * <p>Reads an ESVT file, runs the optimizers and writes the result. The output casts the same rays as the input:
 * <ul>
 *   <li>Memory layout optimization: depth-first sibling blocks, moved off a 64 byte cache line where a later block can take the place</li>
 *   <li>Bandwidth optimization: leaves the nodes as they are</li>
 *   <li>Coalescing optimization: breadth-first sibling blocks, moved off a 64 byte cache line where a later block can take the place</li>
 *   <li>Traversal optimization: leaves the nodes as they are (it works on ray coherence)</li>
 * </ul>
 * The memory and coalescing stages rewrite every child pointer, far pointer and voxel coordinate to follow its node;
 * a file whose pointers do not form a tree is written as it was read.
 *
 * <p>The output reports what is measured and nothing else: the counts of the file, the sibling blocks that lie across a
 * 64 byte line, and the distinct 64 byte lines the CPU traversal touches per ray ({@link ESVTLineMeasure}), before and
 * after. It prints no improvement factor, percentage score or verdict. For every stage it says whether the layout
 * changed, and when a stage that reorders left it as it is, or threw, it says why.
 *
 * @author hal.hildebrand
 */
public class ESVTOptimizeMode {
    private static final Logger log = LoggerFactory.getLogger(ESVTOptimizeMode.class);

    private final ESVTCommandLine.Config config;
    private final PrintStream out;
    private final Clock clock;

    public ESVTOptimizeMode(ESVTCommandLine.Config config) {
        this(config, System.out);
    }

    public ESVTOptimizeMode(ESVTCommandLine.Config config, PrintStream out) {
        this(config, out, Clock.system());
    }

    public ESVTOptimizeMode(ESVTCommandLine.Config config, PrintStream out, Clock clock) {
        this.config = config;
        this.out = out;
        this.clock = Objects.requireNonNull(clock, "clock cannot be null");
    }

    /**
     * Run optimize mode.
     */
    public static int run(ESVTCommandLine.Config config) {
        return new ESVTOptimizeMode(config).execute();
    }

    /**
     * Execute optimization.
     */
    public int execute() {
        try {
            printHeader();

            // Load ESVT file
            phase("Loading ESVT File");
            var inputPath = Path.of(config.inputFile);
            var loadResult = loadESVTFile(inputPath);

            if (loadResult.data == null) {
                error("Failed to load ESVT file: " + loadResult.errorMessage);
                printFooter(false);
                return 1;
            }

            reportInputInfo(loadResult);

            // Analyze before optimization
            phase("Pre-Optimization Analysis");
            var beforeProfile = analyzeData(loadResult.data);
            reportProfile("Before", beforeProfile);

            // Configure pipeline
            phase("Configuring Optimization Pipeline");
            var pipeline = configurePipeline();
            reportPipelineConfig(pipeline);

            // Run optimization
            phase("Running Optimization");
            var startTime = clock.nanoTime();
            var optimizationResult = pipeline.optimize(loadResult.data);
            var optimizationTimeMs = (clock.nanoTime() - startTime) / 1_000_000.0;

            var optimizedData = optimizationResult.optimizedData();
            reportOptimizationResult(optimizationResult, optimizationTimeMs);
            reportLayoutOutcome(loadResult.data, optimizedData, optimizationResult.report().steps());

            // Analyze after optimization
            phase("Post-Optimization Analysis");
            var afterProfile = analyzeData(optimizedData);
            reportProfile("After", afterProfile);

            // Compare before/after
            phase("Before and After");
            reportComparison(beforeProfile, afterProfile);

            // Save output
            if (config.outputFile != null) {
                phase("Saving Optimized ESVT");
                saveOutput(optimizedData, Path.of(config.outputFile));
            }

            // A stage that threw is reported above and its input went on unchanged; the run still wrote its output,
            // but it is not a clean run, so the exit code says so.
            var failed = optimizationResult.report().steps().stream().filter(OptimizationStep::hasError).toList();
            if (!failed.isEmpty()) {
                error(failed.size() + " optimization stage(s) failed: "
                      + failed.stream().map(OptimizationStep::optimizerName).toList());
                printFooter(false);
                return 1;
            }
            printFooter(true);
            return 0;

        } catch (OutOfMemoryError oom) {
            error("Out of memory optimizing " + config.inputFile + "; the tree is too large for this heap");
            printFooter(false);
            return 1;
        } catch (Exception e) {
            error("Optimization failed: " + e.getMessage());
            log.error("Optimization failed", e);
            printFooter(false);
            return 1;
        }
    }

    private LoadResult loadESVTFile(Path path) {
        var result = new LoadResult();

        try {
            result.fileSize = Files.size(path);

            var startTime = clock.nanoTime();
            var deserializer = new ESVTDeserializer();
            result.data = deserializer.deserialize(path);
            result.loadTimeMs = (clock.nanoTime() - startTime) / 1_000_000.0;

        } catch (IOException e) {
            result.errorMessage = e.getMessage();
        }

        return result;
    }

    private void reportInputInfo(LoadResult result) {
        progress("File size:     " + formatBytes(result.fileSize));
        progress("Load time:     " + String.format("%.2f", result.loadTimeMs) + " ms");
        progress("Nodes:         " + result.data.nodeCount());
        progress("Leaves:        " + result.data.leafCount());
        progress("Max depth:     " + result.data.maxDepth());
    }

    /** The pipeline this run uses; a test overrides it to add a stage. */
    protected ESVTOptimizationPipeline configurePipeline() {
        var pipeline = new ESVTOptimizationPipeline();
        pipeline.setClock(clock);

        // The two layout stages each lay the tree out from its structure, so the one added last decides the layout:
        // memory (depth first) last by default, coalescing (breadth first) last with --layout breadth-first.
        if (config.breadthFirst) {
            addMemory(pipeline);
            addBandwidth(pipeline);
            addCoalescing(pipeline);
        } else {
            addCoalescing(pipeline);
            addBandwidth(pipeline);
            addMemory(pipeline);
        }

        // Add traversal optimizer by default
        pipeline.addOptimizer(new ESVTTraversalOptimizer());

        return pipeline;
    }

    private void addMemory(ESVTOptimizationPipeline pipeline) {
        if (config.optimizeMemory) {
            pipeline.addOptimizer(new ESVTMemoryOptimizer());
        }
    }

    private void addBandwidth(ESVTOptimizationPipeline pipeline) {
        if (config.optimizeBandwidth) {
            pipeline.addOptimizer(new ESVTBandwidthOptimizer());
        }
    }

    private void addCoalescing(ESVTOptimizationPipeline pipeline) {
        if (config.optimizeCoalescing) {
            pipeline.addOptimizer(new ESVTCoalescingOptimizer());
        }
    }

    private void reportPipelineConfig(ESVTOptimizationPipeline pipeline) {
        var optimizers = pipeline.getRegisteredOptimizers();
        progress("Registered optimizers:   " + optimizers.size());
        for (var optimizer : optimizers) {
            progress("  - " + optimizer);
        }
        progress("Memory optimization:     " + (config.optimizeMemory ? "enabled" : "disabled"));
        progress("Bandwidth optimization:  " + (config.optimizeBandwidth ? "enabled" : "disabled"));
        progress("Coalescing optimization: " + (config.optimizeCoalescing ? "enabled" : "disabled"));
        progress("Final layout:            " + finalLayout(optimizers)
                 + " (the layout stage that runs last decides it)");
    }

    /**
     * The layout the pipeline ends with, from the stages it holds and not from the option: the last of the memory
     * optimizer (depth first) and the coalescing optimizer (breadth first) in the order they run. With neither enabled
     * the tree keeps the layout it was read with.
     */
    static String finalLayout(java.util.List<String> optimizerNames) {
        var memory = new ESVTMemoryOptimizer().getName();
        var coalescing = new ESVTCoalescingOptimizer().getName();
        String layout = "as read (no layout stage is enabled)";
        for (var name : optimizerNames) {
            if (name.equals(memory)) {
                layout = "depth first";
            } else if (name.equals(coalescing)) {
                layout = "breadth first";
            }
        }
        return layout;
    }

    private void reportOptimizationResult(
            com.hellblazer.luciferase.sparse.optimization.OptimizationResult<ESVTData> result,
            double timeMs) {
        var report = result.report();

        progress("Optimization time:   " + String.format("%.2f", timeMs) + " ms");
        progress("Stages run:          " + report.steps().size());
        for (var step : report.steps()) {
            progress(String.format("  %-28s %8.2f ms  %s", step.optimizerName(), step.executionTimeMs(),
                                   stageOutcome(step)));
        }
        out.println();
    }

    /** What one stage did to the layout, in words: changed, left as it is (with the reason) or failed. */
    private static String stageOutcome(OptimizationStep step) {
        if (step.hasError()) {
            return "FAILED, its input went on unchanged: " + step.getErrorMessage();
        }
        var details = step.details();
        if (Boolean.TRUE.equals(details.get("layoutChanged"))) {
            return "layout changed";
        }
        return "layout left as it is: " + details.get("layoutLeftAsIs");
    }

    /**
     * One plain line when the file's layout is what it was, and why; and one per stage that failed. A stage that does
     * not reorder (bandwidth, traversal) leaves the layout by design and is not repeated here.
     */
    private void reportLayoutOutcome(ESVTData before, ESVTData after, List<OptimizationStep> steps) {
        for (var step : steps) {
            if (step.hasError()) {
                progress("Stage " + step.optimizerName() + " failed: " + step.getErrorMessage()
                         + "; the layout went on without it.");
            }
        }
        if (ESVTLayout.sameLayout(before, after)) {
            var reasons = new ArrayList<String>();
            for (var step : steps) {
                var why = step.details().get("layoutLeftAsIs");
                if (why != null && !"this stage does not reorder nodes".equals(why)) {
                    reasons.add(step.optimizerName() + ": " + why);
                }
            }
            progress("The layout was left as it is" + (reasons.isEmpty() ? "; no stage that reorders ran or changed "
                                                                          + "the order." : ": " + String.join("; ", reasons)
                                                                                            + "."));
        }
    }

    private DataProfile analyzeData(ESVTData data) {
        var profile = new DataProfile();

        profile.nodeCount = data.nodeCount();
        profile.leafCount = data.leafCount();
        profile.internalCount = data.internalCount();
        profile.maxDepth = data.maxDepth();
        profile.contourCount = data.contourCount();
        profile.farPointerCount = data.farPointerCount();
        profile.memoryFootprint = (long) data.nodeCount() * 8;
        profile.isTree = ESVTLayout.isTree(data);
        profile.blocksAcrossCacheLines = new ESVTMemoryOptimizer().blocksSplitAcrossCacheLines(data);
        try {
            profile.lines = ESVTLineMeasure.measure(data);
        } catch (RuntimeException e) {
            // A file whose pointers lead out of the array cannot be traversed; say so instead of a figure
            profile.linesError = e.getMessage();
            log.warn("Lines per ray not measured: {}", e.toString());
        }
        return profile;
    }

    private void reportProfile(String label, DataProfile profile) {
        out.println("  " + label + " Profile:");
        out.println("  ─────────────────────────────────────");
        out.println("    Nodes:             " + profile.nodeCount);
        out.println("    Memory:            " + formatBytes(profile.memoryFootprint));
        out.println("    Far pointers:      " + profile.farPointerCount);
        out.println("    Pointers form a tree: " + (profile.isTree ? "yes" : "no"));
        out.println("    Sibling blocks across a 64 byte line: " + profile.blocksAcrossCacheLines);
        if (profile.lines != null) {
            out.printf("    Node lines per ray: %.3f over all %d rays, %.3f over the %d rays that hit%n",
                       profile.lines.nodeLinesPerRay(), profile.lines.rays(), profile.lines.nodeLinesPerHit(),
                       profile.lines.hits());
            out.printf("    Far-table lines per ray: %.3f%n", profile.lines.farLinesPerRay());
        } else {
            out.println("    Node lines per ray: not measured (" + profile.linesError + ")");
        }
    }

    /** Before and after, as the measured figures with their difference; no score and no verdict. */
    private void reportComparison(DataProfile before, DataProfile after) {
        out.println("  Measured                         Before      After");
        out.println("  ─────────────────────────────────────────────────");
        out.printf("  Sibling blocks across a line   %8d   %8d%n", before.blocksAcrossCacheLines,
                   after.blocksAcrossCacheLines);
        out.printf("  Far pointers                   %8d   %8d%n", before.farPointerCount, after.farPointerCount);
        if (before.lines != null && after.lines != null) {
            out.printf("  Node lines per ray (all)       %8.3f   %8.3f%n", before.lines.nodeLinesPerRay(),
                       after.lines.nodeLinesPerRay());
            out.printf("  Node lines per ray (hits)      %8.3f   %8.3f%n", before.lines.nodeLinesPerHit(),
                       after.lines.nodeLinesPerHit());
            out.printf("  Far-table lines per ray        %8.3f   %8.3f%n", before.lines.farLinesPerRay(),
                       after.lines.farLinesPerRay());
            out.printf("  Rays that hit                  %8d   %8d%n", before.lines.hits(), after.lines.hits());
        } else {
            out.println("  Lines per ray: not measured for one of the two files");
        }
        out.println("  ─────────────────────────────────────────────────");
    }

    private void saveOutput(ESVTData data, Path outputPath) throws IOException {
        var startTime = clock.nanoTime();

        // Written beside the output and moved into place: a failed write leaves no half file under its name
        com.hellblazer.luciferase.render.model.AtomicOutput.write(outputPath, temp -> {
            if (config.useCompression) {
                new ESVTCompressedSerializer(clock).serialize(data, temp);
            } else {
                new ESVTSerializer().serialize(data, temp);
            }
        });

        var saveTimeMs = (clock.nanoTime() - startTime) / 1_000_000.0;
        var fileSize = Files.size(outputPath);

        progress("Output file:   " + outputPath);
        progress("File size:     " + formatBytes(fileSize));
        progress("Save time:     " + String.format("%.2f", saveTimeMs) + " ms");
    }

    // Helper classes

    private static class LoadResult {
        ESVTData data;
        long fileSize;
        double loadTimeMs;
        String errorMessage;
    }

    private static class DataProfile {
        int nodeCount;
        int leafCount;
        int internalCount;
        int maxDepth;
        int contourCount;
        int farPointerCount;
        long memoryFootprint;
        boolean isTree;
        int blocksAcrossCacheLines;
        ESVTLineMeasure.Figures lines;
        String linesError;
    }

    // Formatting helpers

    private void printHeader() {
        if (config.quiet) return;
        out.println();
        out.println("╔══════════════════════════════════════════════════════════════╗");
        out.println("║                  ESVT Optimize Mode                          ║");
        out.println("╚══════════════════════════════════════════════════════════════╝");
        out.println();
    }

    private void printFooter(boolean success) {
        if (config.quiet) return;
        out.println();
        if (success) {
            out.println("╔══════════════════════════════════════════════════════════════╗");
            out.println("║                 Optimization Complete                        ║");
            out.println("╚══════════════════════════════════════════════════════════════╝");
        } else {
            out.println("╔══════════════════════════════════════════════════════════════╗");
            out.println("║                  Optimization Failed                         ║");
            out.println("╚══════════════════════════════════════════════════════════════╝");
        }
        out.println();
    }

    private void phase(String name) {
        if (config.quiet) return;
        out.println();
        out.println("► " + name);
        out.println("─".repeat(62));
    }

    private void progress(String message) {
        if (config.quiet) return;
        out.println("  " + message);
    }

    private void error(String message) {
        out.println("  ✗ ERROR: " + message);
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        } else if (bytes < 1024 * 1024) {
            return String.format("%.2f KB", bytes / 1024.0);
        } else if (bytes < 1024 * 1024 * 1024) {
            return String.format("%.2f MB", bytes / (1024.0 * 1024.0));
        } else {
            return String.format("%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
        }
    }
}
