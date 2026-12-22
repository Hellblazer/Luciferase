package com.hellblazer.luciferase.esvo.app;

import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Objects;
import java.util.TreeSet;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.esvo.core.ESVOOctreeData;
import com.hellblazer.luciferase.esvo.core.OctreeBuilder;
import com.hellblazer.luciferase.esvo.io.ESVOSerializer;
import com.hellblazer.luciferase.geometry.Point3i;
import com.hellblazer.luciferase.render.model.ModelFormatException;
import com.hellblazer.luciferase.render.model.ModelLoader;

/**
 * ESVO build mode: reads a model file and writes an ESVO octree built from it (Luciferase-r8jrw).
 *
 * <p>Input, by extension, through the readers of {@code com.hellblazer.luciferase.render.model} (see
 * {@link ModelLoader}): {@code .obj} and {@code .ply} meshes are surface-voxelized, {@code .vox} and {@code .binvox}
 * are voxel files. The voxels go to {@link OctreeBuilder#buildFromVoxels}, which takes cell indices of a
 * {@code 2^depth} grid.
 *
 * <p>Levels: {@code --levels} is the maximum depth. A mesh is voxelized at {@code 2^min(levels, 9)} voxels along its
 * longest side (512 at most: a surface at 1024 is millions of voxels, past the cap of
 * {@link com.hellblazer.luciferase.render.model.ModelLimits#MAX_VOXELS}); a voxel file keeps its own size. The tree is
 * built at the depth that holds that grid ({@code ceil(log2(grid))}), or at {@code --levels} when that is smaller, in
 * which case the voxels are merged into coarser cells and the output says how many. The model fills the corner
 * {@code [0, grid / 2^depth)} of the octree's unit cube.
 *
 * <p>What this does not do: {@link OctreeBuilder} writes occupancy only, so no contours, colors or normals are built,
 * and {@code --no-contours}, {@code --color-error}, {@code --normal-error}, {@code --contour-error} and
 * {@code --threads} have no effect (the output says so). A failure of any step, an unsupported extension, a model
 * with no voxels and a tree that does not check out all exit 1 and write no file.
 */
public class ESVOBuildMode {

    /** Most levels a mesh is voxelized at: 2^9 = 512 voxels along the longest side. */
    static final int MAX_MESH_LEVELS = 9;

    public static void runBuild(ESVOCommandLine.Config config) {
        runBuild(config, Clock.system());
    }

    /**
     * Runs the build with its elapsed time measured by the given clock; ends the process with status 1 on failure.
     */
    public static void runBuild(ESVOCommandLine.Config config, Clock clock) {
        int code = build(config, clock);
        if (code != 0) {
            System.exit(code);
        }
    }

    /**
     * Runs the build and returns the exit status: 0, or 1 after printing the reason.
     */
    public static int build(ESVOCommandLine.Config config, Clock clock) {
        return build(config, clock, System.out, System.err);
    }

    /**
     * As {@link #build(ESVOCommandLine.Config, Clock)}, writing the progress to {@code out} and the reasons for a
     * failure to {@code err}.
     */
    public static int build(ESVOCommandLine.Config config, Clock clock, PrintStream out, PrintStream err) {
        Objects.requireNonNull(clock, "clock cannot be null");
        out.println("=== ESVO Build Mode ===");
        out.println("Input file: " + config.inputFile);
        out.println("Output file: " + config.outputFile);
        out.println("Octree levels: " + config.numLevels);
        out.println();

        try {
            validateInputs(config);

            // Phase 1: load the model
            out.println("Phase 1: Loading model...");
            var path = new File(config.inputFile).toPath();
            int meshGrid = 1 << Math.min(config.numLevels, MAX_MESH_LEVELS);
            var loaded = ModelLoader.load(path, meshGrid, "--levels");
            var voxels = loaded.model().voxels();
            if (loaded.fromMesh()) {
                out.printf("%s mesh: %s; surface-voxelized at grid %d (the inside is not filled)%n",
                                  loaded.kind(), loaded.meshStats(), loaded.grid());
            } else {
                out.printf("%s voxel file: occupied box %d x %d x %d%n", loaded.kind(),
                                  loaded.model().extentX(), loaded.model().extentY(), loaded.model().extentZ());
            }
            out.printf("Voxels: %,d%n", voxels.size());
            if (voxels.isEmpty()) {
                err.println("\n✗ Build failed: the model has no voxels");
                return 1;
            }

            // Phase 2: choose the depth and fit the voxels to it
            out.println("\nPhase 2: Configuring builder...");
            int fitDepth = Math.max(1, 32 - Integer.numberOfLeadingZeros(loaded.grid() - 1)); // ceil(log2(grid))
            int depth = Math.min(config.numLevels, fitDepth);
            var cells = fit(voxels, fitDepth - depth);
            out.printf("Grid %d needs depth %d; building at depth %d%n", loaded.grid(), fitDepth, depth);
            if (cells.size() < voxels.size()) {
                out.printf("Voxels sharing a cell: %,d of %,d (--levels %d is below the %d the grid needs)%n",
                                  voxels.size() - cells.size(), voxels.size(), config.numLevels, fitDepth);
            }
            out.println("Contours, colors and normals: not built (OctreeBuilder writes occupancy only);"
                               + " --no-contours, --color-error, --normal-error, --contour-error and --threads have no effect");

            // Phase 3: build
            out.println("\nPhase 3: Building octree...");
            var startTime = clock.nanoTime();
            ESVOOctreeData octree;
            try (var builder = new OctreeBuilder(depth)) {
                octree = builder.buildFromVoxels(cells, depth);
            }
            var buildTime = Duration.ofNanos(clock.nanoTime() - startTime);
            out.printf("Build completed in %d.%03ds%n", buildTime.toSeconds(), buildTime.toMillis() % 1000);

            // Phase 4: validate
            out.println("\nPhase 4: Validating octree...");
            var problem = checkTree(octree);
            if (problem != null) {
                err.println("\n✗ Build failed: " + problem);
                return 1;
            }
            out.printf("✓ %,d nodes (%,d leaves, %,d internal), reached once each from the root%n",
                              octree.nodeCount(), octree.leafCount(), octree.internalCount());

            // Phase 5: save
            out.println("\nPhase 5: Saving octree...");
            var target = new File(config.outputFile).getAbsoluteFile().toPath();
            Files.createDirectories(target.getParent());
            var temp = Files.createTempFile(target.getParent(), ".esvo-build-", ".tmp");
            try {
                try (var serializer = new ESVOSerializer()) {
                    serializer.serialize(octree, temp);
                }
                try {
                    Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temp);
            }
            out.printf("Wrote %,d bytes to %s%n", Files.size(target), target);

            printFinalStatistics(out, octree, buildTime, cells.size());
            out.println("\n✓ Build completed successfully!");
            return 0;

        } catch (ModelFormatException e) {
            err.println("\n✗ Build failed: cannot read the input: " + e.getMessage());
            return 1;
        } catch (OutOfMemoryError oom) {
            err.println("\n✗ Build failed: out of memory; lower --levels");
            return 1;
        } catch (IllegalArgumentException | IllegalStateException | IOException e) {
            err.println("\n✗ Build failed: " + e.getMessage());
            return 1;
        }
    }

    /** Voxels shifted right by {@code shift} bits per axis, one point per distinct cell, in a fixed order. */
    private static java.util.List<Point3i> fit(java.util.List<Point3i> voxels, int shift) {
        if (shift <= 0) {
            return voxels;
        }
        var seen = new TreeSet<Long>();
        for (var v : voxels) {
            seen.add(((long) (v.x >> shift) << 40) | ((long) (v.y >> shift) << 20) | (v.z >> shift));
        }
        var out = new ArrayList<Point3i>(seen.size());
        for (long k : seen) {
            out.add(new Point3i((int) (k >> 40), (int) ((k >> 20) & 0xFFFFF), (int) (k & 0xFFFFF)));
        }
        return out;
    }

    private static void validateInputs(ESVOCommandLine.Config config) {
        var inputFile = new File(config.inputFile);
        if (!inputFile.exists()) {
            throw new IllegalArgumentException("Input file does not exist: " + config.inputFile);
        }
        if (!inputFile.canRead()) {
            throw new IllegalArgumentException("Cannot read input file: " + config.inputFile);
        }
        if (!ModelLoader.supported(inputFile.toPath())) {
            throw new IllegalArgumentException("Unsupported file type: " + config.inputFile
                                               + ". Supported: .obj, .ply, .vox, .binvox");
        }
        if (config.numLevels < 1 || config.numLevels > 20) {
            throw new IllegalArgumentException("Octree levels must be between 1 and 20, got: " + config.numLevels);
        }
    }

    /**
     * Walk the tree from node 0: every child index must be inside the array and every node must be reached exactly
     * once. Returns the problem, or null.
     */
    static String checkTree(ESVOOctreeData octree) {
        int n = octree.nodeCount();
        if (n == 0 || !octree.hasNode(0)) {
            return "the octree has no nodes";
        }
        var seen = new boolean[n];
        var stack = new java.util.ArrayDeque<Integer>();
        stack.push(0);
        seen[0] = true;
        int reached = 1;
        var far = octree.getFarPointers();
        while (!stack.isEmpty()) {
            int i = stack.pop();
            var node = octree.getNode(i);
            for (int c = 0; c < 8; c++) {
                if (!node.hasChild(c)) {
                    continue;
                }
                int child = node.getChildIndex(c, i, far);
                if (child <= i || child >= n || !octree.hasNode(child)) {
                    return "node " + i + " names child " + child + " outside the " + n + " nodes (or not after it)";
                }
                if (seen[child]) {
                    return "node " + child + " is the child of two nodes";
                }
                seen[child] = true;
                reached++;
                stack.push(child);
            }
        }
        return reached == n ? null : (n - reached) + " of " + n + " nodes are not reached from the root";
    }

    private static void printFinalStatistics(PrintStream out, ESVOOctreeData octree, Duration buildTime, int cells) {
        out.println("\n=== Build Statistics ===");
        out.printf("Total nodes: %,d%n", octree.nodeCount());
        out.printf("Occupied cells: %,d%n", cells);
        out.printf("Leaf nodes: %,d (%.1f%%)%n", octree.leafCount(),
                          100.0 * octree.leafCount() / octree.nodeCount());
        out.printf("Internal nodes: %,d (%.1f%%)%n", octree.internalCount(),
                          100.0 * octree.internalCount() / octree.nodeCount());
        out.printf("Build time: %d.%03ds%n", buildTime.toSeconds(), buildTime.toMillis() % 1000);
        long bytes = (long) octree.nodeCount() * 8;
        out.printf("Node memory: %,d bytes (%.2f MB)%n", bytes, bytes / (1024.0 * 1024.0));
    }
}
