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
import com.hellblazer.luciferase.esvt.builder.ESVTBuilder;
import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.io.ESVTSerializer;
import com.hellblazer.luciferase.esvt.io.ESVTCompressedSerializer;
import com.hellblazer.luciferase.esvt.optimization.ESVTLayout;
import com.hellblazer.luciferase.esvt.validation.ESVTStructureValidator;
import com.hellblazer.luciferase.render.model.ModelFormatException;
import com.hellblazer.luciferase.render.model.ModelLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Build mode: reads a model file and writes an ESVT file built from it.
 *
 * <p>Input formats, by extension (the readers and what each refuses are documented on
 * {@link com.hellblazer.luciferase.render.model.ModelLoader}):
 * <ul>
 *   <li>{@code .obj}, {@code .ply} - triangle meshes, surface-voxelized at {@code -g/--grid} voxels along the
 *       longest side (a shell: the inside of a closed mesh is not filled)</li>
 *   <li>{@code .vox}, {@code .binvox} - voxel files, used at their own resolution and solid as stored
 *       ({@code -g/--grid} does not apply)</li>
 * </ul>
 * The grid cube (a cube as long as the model's longest side) is scaled to fill 0.1 to 0.9 of the unit cube and the
 * model sits at its low corner on every axis, so it is scaled by one factor (aspect kept) and not centred on its shorter
 * axes; no axis conversion is made between the y-up and z-up conventions of the formats.
 *
 * <p>Build phases: validate the input path, load the model, build with
 * {@link ESVTBuilder#buildFromVoxels(java.util.List, int, int, java.util.List, float[])} at the depth chosen below
 * (contours on unless {@code --no-contours}; a mesh input passes its triangles, so each contour slab is the extent of
 * the triangles in the leaf, and a voxel input passes none, so the slab is the voxel boxes grown by half a voxel),
 * validate the result with {@link ESVTStructureValidator} and
 * {@link ESVTLayout#isTree}, save, report. A failure at any phase, an empty model and an unsupported extension all
 * return 1 and write no file; the output is written to a temporary file beside it and moved into place, so a failed
 * write leaves nothing under the output name.
 *
 * <p>Depth and grid: without {@code -d} the depth is "auto": the shallowest depth at which a leaf is no wider than one
 * voxel of the grid ({@link ESVTBuilder#depthForVoxelPitch}), and no deeper than the leaf budget allows; the output
 * line {@code Depth: N (auto: ...)} says which of the two decided, and is ordinary output. When the budget decided,
 * the tree is coarser than a voxel, and that one case is also reported on the error stream, whatever {@code -q}
 * says. With {@code -d N} the build is at N when it fits (below). Every voxel marks all the leaf tetrahedra of the
 * requested depth its box meets, so the leaves cover the voxels at any depth and an explicit {@code -d/--depth}
 * means what was asked. The leaf count grows about 6 times per level for a sphere shell at grid 40 (5,244 leaves at
 * depth 4, 161,224 at 6, 1,043,672 at 7), and the builder has a leaf budget ({@link ESVTBuilder#DEFAULT_MAX_LEAVES}).
 * When an explicit depth needs more, the build uses the deepest depth that fits and says so on the error stream,
 * whatever {@code -q} says.
 *
 * @author hal.hildebrand
 */
public class ESVTBuildMode {
    private static final Logger log = LoggerFactory.getLogger(ESVTBuildMode.class);

    private final ESVTCommandLine.Config config;
    private final PrintStream out;
    private final PrintStream err;
    private final Clock clock;
    private final int maxLeaves;

    public ESVTBuildMode(ESVTCommandLine.Config config) {
        this(config, System.out);
    }

    public ESVTBuildMode(ESVTCommandLine.Config config, PrintStream out) {
        this(config, out, Clock.system());
    }

    public ESVTBuildMode(ESVTCommandLine.Config config, PrintStream out, Clock clock) {
        this(config, out, System.err, clock, ESVTBuilder.DEFAULT_MAX_LEAVES);
    }

    /**
     * @param err       receives the notice that the depth was lowered, and is not silenced by {@code -q}
     * @param maxLeaves the leaf budget of the build ({@link ESVTBuilder#DEFAULT_MAX_LEAVES} on the command line)
     */
    public ESVTBuildMode(ESVTCommandLine.Config config, PrintStream out, PrintStream err, Clock clock,
                         int maxLeaves) {
        this.config = config;
        this.out = out;
        this.err = Objects.requireNonNull(err, "err cannot be null");
        this.clock = Objects.requireNonNull(clock, "clock cannot be null");
        this.maxLeaves = maxLeaves;
    }

    /**
     * Run build mode.
     */
    public static int run(ESVTCommandLine.Config config) {
        return new ESVTBuildMode(config).execute();
    }

    /**
     * Execute the build process.
     */
    public int execute() {
        try {
            printHeader();

            // Phase 1: Validate input
            phase("Validating input");
            var inputPath = Path.of(config.inputFile);
            if (!validateInput(inputPath)) {
                return 1;
            }

            // Phase 2: Configure builder
            phase("Configuring builder");
            configureBuilder();

            // Phase 3: Load the model (a mesh is voxelized here)
            phase("Loading input data");
            var inputType = detectInputType(inputPath);
            progress("Input type: " + inputType);
            var loadStart = clock.nanoTime();
            var loaded = ModelLoader.load(inputPath, config.gridResolution, ESVTCommandLine.GRID_OPTION);
            var loadTimeMs = (clock.nanoTime() - loadStart) / 1_000_000.0;
            var voxels = loaded.model().voxels();
            if (loaded.fromMesh()) {
                progress("Mesh: " + loaded.meshStats());
                progress("Surface-voxelized at grid " + loaded.grid() + " (the inside of the mesh is not filled)");
            } else {
                progress("Voxel file: occupied box " + loaded.model().extentX() + " x " + loaded.model().extentY()
                         + " x " + loaded.model().extentZ() + ", grid " + loaded.grid()
                         + " (" + ESVTCommandLine.GRID_OPTION + " does not apply to voxel files)");
            }
            progress("Voxels: " + voxels.size() + " (" + String.format("%.2f", loadTimeMs) + " ms)");
            if (voxels.isEmpty()) {
                error("The model has no voxels: " + (loaded.fromMesh() ? "the mesh has no triangles"
                                                                       : "the voxel file is empty"));
                printFooter(false);
                return 1;
            }

            // Phase 4: Build ESVT
            phase("Building ESVT structure");
            var startTime = clock.nanoTime();
            var builder = new ESVTBuilder(config.buildContours ? ESVTBuilder.DEFAULT_CONTOUR_ERROR
                                                               : ESVTBuilder.NO_CONTOURS, maxLeaves);
            boolean auto = config.maxDepth == ESVTCommandLine.AUTO_DEPTH;
            int asked = auto ? ESVTBuilder.depthForVoxelPitch(loaded.grid()) : config.maxDepth;
            int depth = builder.deepestDepthWithinBudget(voxels, asked, loaded.grid());
            if (depth < 1) {
                error("The leaf budget of " + maxLeaves + " is too small for any depth");
                printFooter(false);
                return 1;
            }
            if (auto) {
                progress("Depth: " + depth + " (auto: " + (depth < asked
                    ? "the leaf budget of " + maxLeaves + " leaf tetrahedra allows no deeper; a leaf is "
                      + "wider than one voxel, which needs depth " + asked
                    : "the shallowest depth whose leaf is no wider than one voxel of the grid of " + loaded.grid())
                         + ")");
                if (depth < asked && config.quiet) {
                    err.println("esvt build: the leaf budget of " + maxLeaves + " leaf tetrahedra at grid "
                                + loaded.grid() + " allows depth " + depth + ", a leaf wider than one voxel (depth "
                                + asked + "). A lower " + ESVTCommandLine.GRID_OPTION + " lets a deeper tree fit.");
                }
            } else if (depth < asked) {
                err.println("esvt build: " + ESVTCommandLine.DEPTH_OPTION + " " + config.maxDepth + " needs more than "
                            + maxLeaves + " leaf tetrahedra at grid " + loaded.grid() + "; built at depth " + depth
                            + ". A lower " + ESVTCommandLine.GRID_OPTION + " lets a deeper tree fit.");
            }
            var esvtData = builder.buildFromVoxels(voxels, depth, loaded.grid(), null, loaded.triangles());
            var buildTimeMs = (clock.nanoTime() - startTime) / 1_000_000.0;

            if (esvtData == null || esvtData.nodeCount() == 0) {
                error("Failed to build ESVT structure: no leaf could be placed");
                printFooter(false);
                return 1;
            }

            progress("Build completed in " + String.format("%.2f", buildTimeMs) + " ms");
            progress("Nodes: " + esvtData.nodeCount());
            progress("Leaves: " + esvtData.leafCount());
            progress("Internal: " + esvtData.internalCount());
            progress("Max depth: " + esvtData.maxDepth());
            progress("Depth built: " + depth);

            // Phase 5: Validate output
            phase("Validating ESVT structure");
            if (!validateOutput(esvtData)) {
                error("ESVT validation failed");
                printFooter(false);
                return 1;
            }

            // Phase 6: Save output
            phase("Saving ESVT file");
            var outputPath = Path.of(config.outputFile);
            var saveStartTime = clock.nanoTime();
            saveESVT(esvtData, outputPath);
            var saveTimeMs = (clock.nanoTime() - saveStartTime) / 1_000_000.0;

            var fileSize = Files.size(outputPath);
            progress("Saved to: " + outputPath);
            progress("File size: " + formatBytes(fileSize));
            progress("Save time: " + String.format("%.2f", saveTimeMs) + " ms");

            // Phase 7: Report statistics
            phase("Build Statistics");
            reportStatistics(esvtData, buildTimeMs, fileSize);

            printFooter(true);
            return 0;

        } catch (ModelFormatException e) {
            error("Cannot read the input: " + e.getMessage());
            printFooter(false);
            return 1;
        } catch (OutOfMemoryError oom) {
            error("Out of memory at grid " + config.gridResolution + ", depth "
                  + (config.maxDepth == ESVTCommandLine.AUTO_DEPTH ? "auto" : config.maxDepth) + "; lower "
                  + ESVTCommandLine.GRID_OPTION + " or " + ESVTCommandLine.DEPTH_OPTION);
            printFooter(false);
            return 1;
        } catch (Exception e) {
            error("Build failed: " + e.getMessage());
            log.error("Build failed", e);
            printFooter(false);
            return 1;
        }
    }

    private boolean validateInput(Path inputPath) {
        if (!Files.exists(inputPath)) {
            error("Input file not found: " + inputPath);
            return false;
        }

        if (!Files.isReadable(inputPath)) {
            error("Input file not readable: " + inputPath);
            return false;
        }

        var inputType = detectInputType(inputPath);
        if (inputType == InputType.UNKNOWN) {
            error("Unsupported input format: " + inputPath);
            error("Supported formats: .obj, .ply, .vox, .binvox");
            return false;
        }

        progress("Input file: " + inputPath);
        progress("File size: " + formatBytes(inputPath.toFile().length()));

        return true;
    }

    private void configureBuilder() {
        progress("Depth requested: " + (config.maxDepth == ESVTCommandLine.AUTO_DEPTH ? "auto" : config.maxDepth));
        progress("Grid resolution: " + config.gridResolution);
        progress("Build contours: " + config.buildContours);
    }

    private boolean validateOutput(ESVTData data) {
        var result = new ESVTStructureValidator().validate(data);
        if (!ESVTLayout.isTree(data)) {
            error("The child pointers do not form a tree");
            return false;
        }
        if (!result.valid()) {
            error("Structure check failed: invalid nodes " + result.invalidNodes() + ", pointer errors "
                  + result.pointerErrors() + ", type errors " + result.typeErrors() + ", count mismatches "
                  + result.countMismatches() + ", far pointer errors " + result.farPointerErrors()
                  + ", contour errors " + result.contourErrors());
            for (int i = 0; i < Math.min(5, result.errors().size()); i++) {
                error(result.errors().get(i));
            }
            return false;
        }
        progress("Validation passed: a tree of " + result.totalNodes() + " nodes, no errors");
        return true;
    }

    private void saveESVT(ESVTData data, Path outputPath) throws IOException {
        // Write beside the output and move it into place: a failed write leaves no half file under the output name
        com.hellblazer.luciferase.render.model.AtomicOutput.write(outputPath, temp -> {
            if (config.useCompression) {
                new ESVTCompressedSerializer(clock).serialize(data, temp);
            } else {
                new ESVTSerializer().serialize(data, temp);
            }
        });
    }

    private void reportStatistics(ESVTData data, double buildTimeMs, long fileSize) {
        out.println();
        out.println("  Input file:      " + config.inputFile);
        out.println("  Output file:     " + config.outputFile);
        out.println("  Build time:      " + String.format("%.2f", buildTimeMs) + " ms");
        out.println("  File size:       " + formatBytes(fileSize));
        out.println();
        out.println("  Structure:");
        out.println("    Total nodes:   " + data.nodeCount());
        out.println("    Leaf nodes:    " + data.leafCount());
        out.println("    Internal:      " + data.internalCount());
        out.println("    Max depth:     " + data.maxDepth());
        out.println("    Grid res:      " + data.gridResolution());
        out.println("    Contours:      " + data.contourCount());
        out.println("    Far pointers:  " + data.farPointerCount());
        out.println();

        // Memory analysis
        var nodeBytes = (long) data.nodeCount() * 8;
        var contourBytes = (long) data.contourCount() * 4;
        var farPtrBytes = (long) data.farPointerCount() * 4;
        var totalMemory = nodeBytes + contourBytes + farPtrBytes;

        out.println("  Memory Usage:");
        out.println("    Node data:     " + formatBytes(nodeBytes));
        out.println("    Contour data:  " + formatBytes(contourBytes));
        out.println("    Far pointers:  " + formatBytes(farPtrBytes));
        out.println("    Total:         " + formatBytes(totalMemory));
        out.println();

        // Compression ratio if applicable
        if (config.useCompression && fileSize < totalMemory) {
            var ratio = (double) fileSize / totalMemory;
            out.println("  Compression:     " + String.format("%.1f%%", (1.0 - ratio) * 100) + " reduction");
        }

        // Performance estimates
        var nodesPerMs = data.nodeCount() / buildTimeMs;
        out.println("  Performance:");
        out.println("    Build rate:    " + String.format("%.0f", nodesPerMs) + " nodes/ms");
        out.println("    Bytes/node:    " + String.format("%.2f", (double) fileSize / data.nodeCount()));
    }

    private InputType detectInputType(Path path) {
        var filename = path.getFileName().toString().toLowerCase();
        if (filename.endsWith(".obj")) {
            return InputType.OBJ;
        } else if (filename.endsWith(".ply")) {
            return InputType.PLY;
        } else if (filename.endsWith(".vox")) {
            return InputType.VOX;
        } else if (filename.endsWith(".binvox")) {
            return InputType.BINVOX;
        }
        return InputType.UNKNOWN;
    }

    private void printHeader() {
        if (config.quiet) return;
        out.println();
        out.println("╔══════════════════════════════════════════════════════════════╗");
        out.println("║                    ESVT Build Mode                           ║");
        out.println("╚══════════════════════════════════════════════════════════════╝");
        out.println();
    }

    private void printFooter(boolean success) {
        if (config.quiet) return;
        out.println();
        if (success) {
            out.println("╔══════════════════════════════════════════════════════════════╗");
            out.println("║                    Build Successful                          ║");
            out.println("╚══════════════════════════════════════════════════════════════╝");
        } else {
            out.println("╔══════════════════════════════════════════════════════════════╗");
            out.println("║                    Build Failed                              ║");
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

    private enum InputType {
        OBJ, PLY, VOX, BINVOX, UNKNOWN
    }
}
