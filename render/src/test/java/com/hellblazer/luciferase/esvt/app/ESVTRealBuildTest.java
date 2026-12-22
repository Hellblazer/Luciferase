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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import com.hellblazer.luciferase.esvt.builder.ESVTBuilder;
import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.io.ESVTDeserializer;
import com.hellblazer.luciferase.esvt.optimization.ESVTLayout;
import com.hellblazer.luciferase.esvt.traversal.ESVTRay;
import com.hellblazer.luciferase.esvt.traversal.ESVTTraversal;
import com.hellblazer.luciferase.esvt.validation.ESVTStructureValidator;
import com.hellblazer.luciferase.render.model.ModelFixtures;
import com.hellblazer.luciferase.render.model.ModelLoader;

/**
 * The {@code build} command builds for real (Luciferase-r8jrw): from each of OBJ, PLY, VOX and BINVOX it writes a
 * file that passes the structure validator in its default mode, is a tree, and that CPU rays cast through the way the
 * model is shaped. The model is one sphere, so the ground truth is analytic, at two grids (24 and 40) and two depths
 * (5 and 6), with no depth lowered:
 *
 * <ul>
 *   <li>a ray that passes through the sphere's inscribed ball (0.985 of the radius) must hit: the surface voxels are
 *       boxes and the leaves cover the boxes;</li>
 *   <li>a hit lies within {@code sqrt(3) * (pitch + leaf)} of the sphere (and the mesh's deviation, bounded by 0.0034): a
 *       leaf that meets a voxel box lies in the cell around it, a box holds a point of the surface;</li>
 *   <li>the count of rays that hit lies between the count of those two silhouettes.</li>
 * </ul>
 *
 * <p>The mesh formats are the sphere mesh itself; VOX and BINVOX hold the voxels of that mesh at the same grid, so all
 * four describe the same solid shell. Files are written by the test into a temp directory.
 */
@Timeout(300)
class ESVTRealBuildTest {

    static final int GRID = 40;
    static final int DEPTH = 6;
    /** An upper bound on the mesh sphere's deviation from the sphere through its vertices, in the unit cube: 0.4 * (1 - cos(pi / 24)) = 0.00342 (the mesh's own deviation is smaller). */
    static final float MESH_DEVIATION = 0.0034f;

    @TempDir
    Path dir;

    /** What a build produced. */
    record Built(int exit, String output, Path file) {
    }

    private Built build(Path input, int grid, int depth, boolean contours) throws IOException {
        var config = new ESVTCommandLine.Config();
        config.inputFile = input.toString();
        var out = dir.resolve(input.getFileName() + ".esvt");
        config.outputFile = out.toString();
        config.gridResolution = grid;
        config.maxDepth = depth;
        config.buildContours = contours;
        var bytes = new ByteArrayOutputStream();
        var stream = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        // one stream for standard output and for errors, so a refusal and a depth notice both show in the text
        int exit = new ESVTBuildMode(config, stream, stream, com.hellblazer.luciferase.common.time.Clock.system(),
                                     ESVTBuilder.DEFAULT_MAX_LEAVES).execute();
        return new Built(exit, bytes.toString(StandardCharsets.UTF_8), out);
    }

    /** The four inputs for one sphere, keyed by file name. */
    private Map<String, Path> sphereInputs() throws IOException {
        return sphereInputs(GRID);
    }

    private Map<String, Path> sphereInputs(int grid) throws IOException {
        var mesh = ModelFixtures.sphere();
        var m = new LinkedHashMap<String, Path>();
        m.put("sphere.obj", ModelFixtures.writeObj(dir.resolve("sphere.obj"), mesh));
        m.put("sphere-ascii.ply", ModelFixtures.writePlyAscii(dir.resolve("sphere-ascii.ply"), mesh));
        m.put("sphere-bin.ply", ModelFixtures.writePlyBinary(dir.resolve("sphere-bin.ply"), mesh));
        var voxels = com.hellblazer.luciferase.render.model.TriangleVoxelizer.voxelize(mesh, grid, dir.resolve("sphere.obj"))
                                                                              .voxels();
        Files.write(dir.resolve("sphere.binvox"),
                    ModelFixtures.binvox(grid, 2, voxels));
        m.put("sphere.binvox", dir.resolve("sphere.binvox"));
        var vox = new ModelFixtures.Vox(150);
        var xyz = voxels.stream().map(p -> new int[] {p.x, p.y, p.z}).toArray(int[][]::new);
        vox.model(grid, grid, grid, xyz);
        m.put("sphere.vox", vox.write(dir.resolve("sphere.vox")));
        return m;
    }

    private static ESVTData read(Path file) throws IOException {
        try (var in = new ESVTDeserializer()) {
            return in.deserialize(file);
        }
    }

    /** The sphere in the unit cube the readers see, from the voxels that were built. */
    private record Sphere(float[] centre, float radius, float pitch) {
    }

    /**
     * The sphere in the unit cube, from the stated mapping and not from the builder's frame: the grid is a cube that
     * fills 0.1 to 0.9 and the sphere spans the whole grid, so its centre is 0.5 and its radius 0.4, and a voxel is
     * 0.8 / grid of the cube.
     */
    private static Sphere sphereOf(int grid) {
        return new Sphere(new float[] {0.5f, 0.5f, 0.5f}, 0.4f, 0.8f / grid);
    }

    private record Rays(int analytic, int mustHit, int mayHit, int hits, int missedInner, int hitOutside,
                        double maxSurface) {
    }

    private Rays cast(ESVTData data, Sphere s, float leaf, float[] d) {
        var tr = new ESVTTraversal();
        // a basis perpendicular to d
        float[] up = Math.abs(d[1]) < 0.9f ? new float[] {0, 1, 0} : new float[] {1, 0, 0};
        float[] u = cross(d, up);
        norm(u);
        float[] v = cross(d, u);
        norm(v);
        int n = 48;
        float reach = 1.25f * s.radius;
        int analytic = 0, mustHitCount = 0, mayHitCount = 0, hits = 0, missedInner = 0, hitOutside = 0;
        double maxSurface = 0;
        float outer = s.radius + 1.7320508f * (s.pitch + leaf) + MESH_DEVIATION;
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) {
                float a = ((i + 0.5f) / n * 2 - 1) * reach, b = ((j + 0.5f) / n * 2 - 1) * reach;
                float ox = s.centre[0] + a * u[0] + b * v[0] - 2 * d[0];
                float oy = s.centre[1] + a * u[1] + b * v[1] - 2 * d[1];
                float oz = s.centre[2] + a * u[2] + b * v[2] - 2 * d[2];
                float perp = (float) Math.hypot(a, b);
                if (perp <= s.radius) {
                    analytic++;
                }
                boolean mustHit = perp <= 0.985f * s.radius;
                boolean mayHit = perp <= outer;
                if (mustHit) {
                    mustHitCount++;
                }
                if (mayHit) {
                    mayHitCount++;
                }
                var r = tr.castRay(new ESVTRay(ox, oy, oz, d[0], d[1], d[2]), data.nodes(),
                                   data.hasContours() ? data.contours() : null, data.farPointers(), 0);
                if (r.hit) {
                    hits++;
                    if (!mayHit) {
                        hitOutside++;
                    }
                    double dist = Math.abs(Math.sqrt(sq(r.x - s.centre[0]) + sq(r.y - s.centre[1])
                                                     + sq(r.z - s.centre[2])) - s.radius);
                    maxSurface = Math.max(maxSurface, dist);
                } else if (mustHit) {
                    missedInner++;
                }
            }
        }
        return new Rays(analytic, mustHitCount, mayHitCount, hits, missedInner, hitOutside, maxSurface);
    }

    private static double sq(double x) {
        return x * x;
    }

    private static float[] cross(float[] a, float[] b) {
        return new float[] {a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]};
    }

    private static void norm(float[] a) {
        float l = (float) Math.sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2]);
        a[0] /= l;
        a[1] /= l;
        a[2] /= l;
    }

    static final float[][] DIRECTIONS = {{1, 0.3f, 0.2f}, {-0.6f, 0.5f, -0.4f}, {0.2f, -1, 0.35f}, {0.3f, 0.4f, -1},
                                         {-0.5f, -0.7f, 0.6f}, {0.1f, 0.9f, 0.45f}};

    @Test
    void eachFormatBuildsATreeThatRaysHitWhereTheSphereIs() throws Exception {
        var failures = new ArrayList<String>();
        // grid, depth, contours, voxel formats contoured: the whole matrix plain, the contoured tree at the corners. A
        // mesh (.obj, .ply) carries its triangles to the builder and gets thin slabs at every depth; a voxel file
        // (.vox, .binvox) has only its voxels, so its slab is the boxes grown by half a voxel, and where every leaf is
        // no wider than that slab (grid 24 depth 5) nothing is trimmed and the tree has no contour at all; grid 40
        // depth 6 and grid 24 depth 4 still have some
        int[][] runs = {{40, 6, 0, 0}, {40, 6, 1, 1}, {40, 5, 0, 0}, {24, 6, 0, 0}, {24, 5, 0, 0}, {24, 5, 1, 0},
                        {24, 4, 1, 1}};
        for (var run : runs) {
            int grid = run[0], depth = run[1];
            boolean contours = run[2] == 1;
            float leaf = 1.0f / (1 << depth);
            var sphere = sphereOf(grid);
            for (var e : sphereInputs(grid).entrySet()) {
                var built = build(e.getValue(), grid, depth, contours);
                var label = "grid " + grid + " depth " + depth + " " + e.getKey() + (contours ? " contoured" : " plain");
                assertEquals(0, built.exit, label + ": " + built.output);
                assertFalse(built.output.contains("built at depth"), label + ": no depth is lowered: " + built.output);
                assertTrue(Files.size(built.file) > 100, label + ": the file is written");
                var data = read(built.file);
                var verdict = new ESVTStructureValidator().validate(data);
                assertTrue(verdict.valid(), label + ": " + verdict.errors());
                assertTrue(ESVTLayout.isTree(data), label + ": the child pointers form a tree");
                boolean meshInput = e.getKey().endsWith(".obj") || e.getKey().endsWith(".ply");
                assertEquals(contours && (meshInput || run[3] == 1), data.hasContours(), label);
                assertTrue(data.leafCount() >= 1000, label + ": a shell of this sphere is thousands of voxels, got "
                                                     + data.leafCount() + " leaves");
                int totalMust = 0, totalMay = 0, totalHits = 0, totalAnalytic = 0;
                double worst = 0;
                for (var d : DIRECTIONS) {
                    float[] dir = d.clone();
                    norm(dir);
                    var r = cast(data, sphere, leaf, dir);
                    totalMust += r.mustHit;
                    totalMay += r.mayHit;
                    totalHits += r.hits;
                    totalAnalytic += r.analytic;
                    worst = Math.max(worst, r.maxSurface);
                    if (r.missedInner != 0) {
                        failures.add(label + " dir " + java.util.Arrays.toString(d) + ": " + r.missedInner
                                     + " rays through the inscribed ball missed");
                    }
                    if (r.hitOutside != 0) {
                        failures.add(label + " dir " + java.util.Arrays.toString(d) + ": " + r.hitOutside
                                     + " hits outside the silhouette bound");
                    }
                }
                float bound = 1.7320508f * (sphere.pitch + leaf) + MESH_DEVIATION;
                System.out.printf("REAL BUILD %s: %d nodes, %d leaves; of %d rays through the sphere, %d must hit and %d "
                                  + "may; %d hit; farthest hit %.4f from the surface (bound %.4f, pitch %.4f, leaf %.4f)%n",
                                  label, data.nodeCount(), data.leafCount(), totalAnalytic, totalMust, totalMay,
                                  totalHits, worst, bound, sphere.pitch, leaf);
                assertTrue(totalHits >= totalMust && totalHits <= totalMay,
                           label + ": " + totalHits + " hits, the two silhouettes allow " + totalMust + ".." + totalMay);
                assertTrue(worst <= bound, label + ": a hit " + worst + " from the surface, bound " + bound);
            }
        }
        assertTrue(failures.isEmpty(), String.join("; ", failures));
    }

    // ---------------------------------------------------------------- the auto depth

    private Built buildWithBudget(Path input, int grid, int depth, int maxLeaves, boolean quiet) throws IOException {
        var config = new ESVTCommandLine.Config();
        config.inputFile = input.toString();
        var out = dir.resolve(input.getFileName() + "." + maxLeaves + "." + depth + ".esvt");
        config.outputFile = out.toString();
        config.gridResolution = grid;
        config.maxDepth = depth;
        config.quiet = quiet;
        var bytes = new ByteArrayOutputStream();
        var errBytes = new ByteArrayOutputStream();
        int exit = new ESVTBuildMode(config, new PrintStream(bytes, true, StandardCharsets.UTF_8),
                                     new PrintStream(errBytes, true, StandardCharsets.UTF_8),
                                     com.hellblazer.luciferase.common.time.Clock.system(), maxLeaves).execute();
        // the standard output, then what went to the error stream under a marker
        return new Built(exit, bytes.toString(StandardCharsets.UTF_8) + "\n[stderr]" + errBytes.toString(StandardCharsets.UTF_8),
                         out);
    }

    /** The depth the pitch rule gives, from first principles: the first d with 2^-d <= 0.8 / grid. */
    private static int pitchDepthByDefinition(int grid) {
        int d = 1;
        while (Math.pow(2, -d) > 0.8 / grid) {
            d++;
        }
        return d;
    }

    @Test
    void theAutoDepthIsTheShallowestDepthWhoseLeafIsNoWiderThanAVoxel() {
        for (int grid : new int[] {16, 24, 32, 40, 64, 100, 128, 256, 1000, 4096}) {
            int d = ESVTBuilder.depthForVoxelPitch(grid);
            assertEquals(pitchDepthByDefinition(grid), d, "grid " + grid);
            assertTrue(Math.pow(2, -d) <= 0.8 / grid, "grid " + grid + ": a leaf at depth " + d + " is wider than a voxel");
            assertTrue(d == 1 || Math.pow(2, -(d - 1)) > 0.8 / grid, "grid " + grid + ": depth " + (d - 1) + " would do");
        }
        assertEquals(5, ESVTBuilder.depthForVoxelPitch(24));
        assertEquals(6, ESVTBuilder.depthForVoxelPitch(40));
    }

    @Test
    void theAutoDepthIsAtLeastOneAndNeverPastTheTreesTwentyOneLevels() {
        assertEquals(1, ESVTBuilder.depthForVoxelPitch(1));
        assertEquals(2, ESVTBuilder.depthForVoxelPitch(2)); // 0.4 wide: a leaf of depth 1 is 0.5
        assertEquals(2, ESVTBuilder.depthForVoxelPitch(3)); // 0.267 wide: a leaf of depth 2 is 0.25
        assertEquals(3, ESVTBuilder.depthForVoxelPitch(4)); // 0.2 wide
        // 2^-21 * grid = 0.8 at grid 1,677,721.6: the last grid whose pitch depth is 21 and then the cap
        assertEquals(21, ESVTBuilder.depthForVoxelPitch(1_677_721));
        assertEquals(ESVTBuilder.MAX_DEPTH, ESVTBuilder.depthForVoxelPitch(Integer.MAX_VALUE));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                                                      () -> ESVTBuilder.depthForVoxelPitch(0));
    }

    @Test
    void withNoDepthASmallGridIsBuiltAtTheDepthTheVoxelPitchGives() throws Exception {
        var obj = sphereInputs(24).get("sphere.obj");
        var built = buildWithBudget(obj, 24, ESVTCommandLine.AUTO_DEPTH, ESVTBuilder.DEFAULT_MAX_LEAVES, false);
        assertEquals(0, built.exit, built.output);
        assertTrue(built.output.contains("Depth: 5 (auto: the shallowest depth whose leaf is no wider than one voxel of "
                                         + "the grid of 24)"), built.output);
        assertEquals(5, read(built.file).maxDepth(), built.output);
        assertEquals("", built.output.substring(built.output.indexOf("[stderr]") + 8), "no warning on the error stream");
        assertFalse(built.output.toLowerCase().contains("warn"), built.output);
        // and the same under -q: the line is ordinary output, which -q drops, and still nothing on stderr
        var quiet = buildWithBudget(obj, 24, ESVTCommandLine.AUTO_DEPTH, ESVTBuilder.DEFAULT_MAX_LEAVES, true);
        assertEquals(0, quiet.exit);
        assertEquals("", quiet.output.substring(quiet.output.indexOf("[stderr]") + 8));
    }

    @Test
    void withNoDepthALargeGridIsBuiltAtTheDeepestDepthTheLeafBudgetAllows() throws Exception {
        // grid 128 wants depth 8; with a budget of 300,000 leaves the shell fits at depth 6 or so and not deeper. (The
        // default budget of 3,000,000 at the default grid 256 is the same rule at a size this test would take minutes for.)
        int budget = 300_000;
        var obj = sphereInputs(128).get("sphere.obj");
        int pitch = ESVTBuilder.depthForVoxelPitch(128);
        assertEquals(8, pitch);
        var built = buildWithBudget(obj, 128, ESVTCommandLine.AUTO_DEPTH, budget, false);
        assertEquals(0, built.exit, built.output);
        var m = java.util.regex.Pattern.compile("Depth: (\\d+) \\(auto: the leaf budget of 300000 leaf tetrahedra allows "
                                                + "no deeper; a leaf is wider than one voxel, which needs depth 8\\)")
                                       .matcher(built.output);
        assertTrue(m.find(), built.output);
        int chosen = Integer.parseInt(m.group(1));
        assertTrue(chosen >= 1 && chosen < pitch, "" + chosen);
        var data = read(built.file);
        assertEquals(chosen, data.maxDepth());
        assertTrue(data.leafCount() <= budget, "within the budget: " + data.leafCount());
        assertEquals("", built.output.substring(built.output.indexOf("[stderr]") + 8), "no warning on the error stream");
        // under -q the progress line is dropped, and this one case, a tree coarser than a voxel, is said on stderr
        var quiet = buildWithBudget(obj, 128, ESVTCommandLine.AUTO_DEPTH, budget, true);
        assertEquals(0, quiet.exit, quiet.output);
        var quietErr = quiet.output.substring(quiet.output.indexOf("[stderr]") + 8);
        assertTrue(quietErr.contains("the leaf budget of 300000 leaf tetrahedra at grid 128 allows depth " + chosen
                                     + ", a leaf wider than one voxel (depth 8)"), quietErr);
        assertFalse(quiet.output.substring(0, quiet.output.indexOf("[stderr]")).contains("Depth:"), quiet.output);
        // one level deeper does not fit: the budget decided
        var voxels = com.hellblazer.luciferase.render.model.ModelLoader.load(obj, 128, ESVTCommandLine.GRID_OPTION)
                                                                        .model().voxels();
        var tooMany = new ESVTBuilder(ESVTBuilder.NO_CONTOURS, budget);
        org.junit.jupiter.api.Assertions.assertThrows(ESVTBuilder.TreeTooLargeException.class,
                                                      () -> tooMany.buildFromVoxels(voxels, chosen + 1, 128));
        System.out.printf("AUTO DEPTH budget: grid 128, pitch depth %d, budget %d: built at %d with %d leaves%n", pitch,
                          budget, chosen, data.leafCount());
    }

    @Test
    void anExplicitDepthIsUsedAsAskedAndLoweredOnlyWithTheNoticeOnStandardError() throws Exception {
        var obj = sphereInputs(24).get("sphere.obj");
        var asked = buildWithBudget(obj, 24, 3, ESVTBuilder.DEFAULT_MAX_LEAVES, false);
        assertEquals(0, asked.exit, asked.output);
        assertEquals(3, read(asked.file).maxDepth());
        assertTrue(asked.output.contains("Depth requested: 3") && asked.output.contains("Depth built: 3"), asked.output);
        assertFalse(asked.output.contains("auto"), asked.output);
        assertEquals("", asked.output.substring(asked.output.indexOf("[stderr]") + 8));
        // deeper than the pitch rule gives (5): built as asked
        var deep = buildWithBudget(obj, 24, 6, ESVTBuilder.DEFAULT_MAX_LEAVES, false);
        assertEquals(6, read(deep.file).maxDepth(), deep.output);
        // past the budget: lowered, said on standard error
        var lowered = buildWithBudget(obj, 24, 6, 50_000, true);
        assertEquals(0, lowered.exit, lowered.output);
        var err = lowered.output.substring(lowered.output.indexOf("[stderr]") + 8);
        assertTrue(err.contains("-d/--depth 6 needs more than 50000 leaf") && err.contains("built at depth"), err);
    }

    @Test
    void theSphereOracleHoldsAtTheAutoDepthOnTwoGrids() throws Exception {
        for (int grid : new int[] {40, 24}) {
            var sphere = sphereOf(grid);
            for (var e : sphereInputs(grid).entrySet()) {
                var built = buildWithBudget(e.getValue(), grid, ESVTCommandLine.AUTO_DEPTH, ESVTBuilder.DEFAULT_MAX_LEAVES,
                                            false);
                var label = "grid " + grid + " auto " + e.getKey();
                assertEquals(0, built.exit, label + ": " + built.output);
                var data = read(built.file);
                int depth = data.maxDepth();
                assertEquals(ESVTBuilder.depthForVoxelPitch(grid), depth, label);
                float leaf = 1.0f / (1 << depth);
                int must = 0, may = 0, hits = 0, analytic = 0;
                double worst = 0;
                for (var d : DIRECTIONS) {
                    float[] dir = d.clone();
                    norm(dir);
                    var r = cast(data, sphere, leaf, dir);
                    assertEquals(0, r.missedInner, label + " dir " + java.util.Arrays.toString(d)
                                                   + ": rays through the inscribed ball missed");
                    assertEquals(0, r.hitOutside, label + " dir " + java.util.Arrays.toString(d)
                                                  + ": hits outside the silhouette bound");
                    must += r.mustHit;
                    may += r.mayHit;
                    hits += r.hits;
                    analytic += r.analytic;
                    worst = Math.max(worst, r.maxSurface);
                }
                float bound = 1.7320508f * (sphere.pitch + leaf) + MESH_DEVIATION;
                System.out.printf("AUTO DEPTH %s: depth %d, %d leaves; of %d rays through the sphere, %d must hit and %d may; "
                                  + "%d hit; farthest hit %.4f from the surface (bound %.4f)%n", label, depth,
                                  data.leafCount(), analytic, must, may, hits, worst, bound);
                assertTrue(hits >= must && hits <= may, label + ": " + hits + " hits, the silhouettes allow " + must + ".."
                                                        + may);
                assertTrue(worst <= bound, label + ": a hit " + worst + " from the surface, bound " + bound);
            }
        }
    }

    @Test
    void theFourFormatsGiveTheSameShell() throws Exception {
        var counts = new LinkedHashMap<String, Integer>();
        for (var e : sphereInputs().entrySet()) {
            var built = build(e.getValue(), GRID, DEPTH, false);
            assertEquals(0, built.exit, built.output);
            counts.put(e.getKey(), read(built.file).leafCount());
        }
        int ref = counts.get("sphere.obj");
        for (var e : counts.entrySet()) {
            assertEquals(ref, e.getValue().intValue(), e.getKey() + " leaves, against " + ref + " for the OBJ: "
                                                       + counts);
        }
    }

    // ---------------------------------------------------------------- refusals

    private Built buildExpectFailure(Path input) throws IOException {
        var built = build(input, 32, 6, true);
        assertEquals(1, built.exit, built.output);
        assertFalse(Files.exists(built.file), "no output file is written on failure: " + built.output);
        return built;
    }

    @Test
    void anUnsupportedExtensionExitsNonZeroAndNamesTheSupportedOnes() throws Exception {
        var f = Files.writeString(dir.resolve("thing.stl"), "solid x\nendsolid x\n");
        var built = buildExpectFailure(f);
        assertTrue(built.output.contains(".obj") && built.output.contains(".binvox"), built.output);
        assertFalse(built.output.contains(".esvt,") || built.output.contains(", .esvt"),
                    "the message lists no .esvt input: " + built.output);
    }

    @Test
    void aModelWithNoTrianglesExitsNonZero() throws Exception {
        var f = Files.writeString(dir.resolve("none.obj"), "v 0 0 0\nv 1 0 0\nv 0 1 0\n");
        var built = buildExpectFailure(f);
        assertTrue(built.output.contains("no voxels"), built.output);
    }

    @Test
    void aMalformedFileExitsNonZeroWithTheFileNameAndAnOffset() throws Exception {
        var f = Files.writeString(dir.resolve("bad.obj"), "v 0 0 0\nv 1 0 0\nv 0 1 0\nf 1 2 9\n");
        var built = buildExpectFailure(f);
        assertTrue(built.output.contains("bad.obj") && built.output.contains("offset"), built.output);
        var bin = Files.write(dir.resolve("cut.binvox"), "#binvox 1\ndim 4 4 4\ndata\n".getBytes());
        var b2 = buildExpectFailure(bin);
        assertTrue(b2.output.contains("cut.binvox"), b2.output);
    }

    @Test
    void aMissingInputExitsNonZero() throws Exception {
        buildExpectFailure(dir.resolve("absent.obj"));
    }

    @Test
    void aVoxelFileIgnoresTheGridResolutionAndSaysSo() throws Exception {
        var inputs = sphereInputs();
        var built = build(inputs.get("sphere.binvox"), 512, DEPTH, false);
        assertEquals(0, built.exit, built.output);
        assertTrue(built.output.contains("-g/--grid does not apply"), built.output);
    }
}
