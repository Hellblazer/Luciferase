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
 * model is shaped. The model is one sphere, so the ground truth is analytic: a ray that passes through the sphere
 * must hit, a ray that misses it by more than a leaf must not, and every hit lies within a leaf and a voxel of the
 * surface.
 *
 * <p>The mesh formats are the sphere mesh itself; VOX and BINVOX hold the voxels of that mesh at the same grid, so all
 * four describe the same solid shell. Files are written by the test into a temp directory.
 */
@Timeout(300)
class ESVTRealBuildTest {

    static final int GRID = 40;
    static final int DEPTH = 12;                // the command-line default; the build lowers it
    static final int USED_DEPTH = 4;            // ESVTBuildMode.effectiveDepth(12, 40): 2^4 * 1.6 <= 40 < 2^5 * 1.6
    static final float LEAF = 1.0f / (1 << USED_DEPTH);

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
        int exit = new ESVTBuildMode(config, new PrintStream(bytes, true, StandardCharsets.UTF_8)).execute();
        return new Built(exit, bytes.toString(StandardCharsets.UTF_8), out);
    }

    /** The four inputs for one sphere, keyed by file name. */
    private Map<String, Path> sphereInputs() throws IOException {
        var mesh = ModelFixtures.sphere();
        var m = new LinkedHashMap<String, Path>();
        m.put("sphere.obj", ModelFixtures.writeObj(dir.resolve("sphere.obj"), mesh));
        m.put("sphere-ascii.ply", ModelFixtures.writePlyAscii(dir.resolve("sphere-ascii.ply"), mesh));
        m.put("sphere-bin.ply", ModelFixtures.writePlyBinary(dir.resolve("sphere-bin.ply"), mesh));
        var voxels = com.hellblazer.luciferase.render.model.TriangleVoxelizer.voxelize(mesh, GRID, dir.resolve("sphere.obj"))
                                                                              .voxels();
        Files.write(dir.resolve("sphere.binvox"),
                    ModelFixtures.binvox(GRID, 2, voxels));
        m.put("sphere.binvox", dir.resolve("sphere.binvox"));
        var vox = new ModelFixtures.Vox(150);
        var xyz = voxels.stream().map(p -> new int[] {p.x, p.y, p.z}).toArray(int[][]::new);
        vox.model(GRID, GRID, GRID, xyz);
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

    private Sphere sphereOf(Path input, int grid) throws IOException {
        var loaded = ModelLoader.load(input, grid);
        var frame = ESVTBuilder.voxelFrame(loaded.model().voxels(), loaded.grid());
        // the sphere spans the grid: its centre is the middle of the grid, a voxel's point is its low corner (-0.5),
        // and the radius is half the grid
        double g = loaded.fromMesh() ? grid : loaded.grid();
        double c = g / 2.0 - 0.5, r = g / 2.0;
        float coord = 1 << 21;
        float[] centre = new float[3];
        float[] off = {frame.offsetX(), frame.offsetY(), frame.offsetZ()};
        for (int a = 0; a < 3; a++) {
            centre[a] = (float) ((c * frame.scale() + off[a]) / coord);
        }
        return new Sphere(centre, (float) (r * frame.scale() / coord), frame.scale() / coord);
    }

    private record Rays(int analytic, int mustHit, int hits, int missedInner, int hitOutside, double maxSurface) {
    }

    private Rays cast(ESVTData data, Sphere s, float[] d) {
        var tr = new ESVTTraversal();
        // a basis perpendicular to d
        float[] up = Math.abs(d[1]) < 0.9f ? new float[] {0, 1, 0} : new float[] {1, 0, 0};
        float[] u = cross(d, up);
        norm(u);
        float[] v = cross(d, u);
        norm(v);
        int n = 48;
        float reach = 1.25f * s.radius;
        int analytic = 0, mustHitCount = 0, hits = 0, missedInner = 0, hitOutside = 0;
        double maxSurface = 0;
        float tol = LEAF + 1.5f * s.pitch;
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
                boolean mustHit = perp <= s.radius - tol;
                boolean mayHit = perp <= s.radius + tol;
                if (mustHit) {
                    mustHitCount++;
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
        return new Rays(analytic, mustHitCount, hits, missedInner, hitOutside, maxSurface);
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
        for (var e : sphereInputs().entrySet()) {
            for (boolean contours : new boolean[] {false, true}) {
                var built = build(e.getValue(), GRID, DEPTH, contours);
                var label = e.getKey() + (contours ? " contoured" : " plain");
                assertEquals(0, built.exit, label + ": " + built.output);
                assertTrue(Files.size(built.file) > 100, label + ": the file is written");
                var data = read(built.file);
                var verdict = new ESVTStructureValidator().validate(data);
                assertTrue(verdict.valid(), label + ": " + verdict.errors());
                assertTrue(ESVTLayout.isTree(data), label + ": the child pointers form a tree");
                assertEquals(contours, data.hasContours(), label);
                assertTrue(data.leafCount() >= 1500, label + ": a shell of a 40 grid sphere is thousands of voxels, got "
                                                     + data.leafCount() + " leaves");
                var sphere = sphereOf(e.getValue(), GRID);
                int totalMust = 0, totalHits = 0, totalAnalytic = 0;
                double worst = 0;
                for (var d : DIRECTIONS) {
                    float[] dir = d.clone();
                    norm(dir);
                    var r = cast(data, sphere, dir);
                    totalMust += r.mustHit;
                    totalHits += r.hits;
                    totalAnalytic += r.analytic;
                    worst = Math.max(worst, r.maxSurface);
                    if (r.missedInner != 0) {
                        failures.add(label + " dir " + java.util.Arrays.toString(d) + ": " + r.missedInner
                                     + " rays through the sphere missed");
                    }
                    if (r.hitOutside != 0) {
                        failures.add(label + " dir " + java.util.Arrays.toString(d) + ": " + r.hitOutside
                                     + " hits outside the sphere's silhouette");
                    }
                    if (r.hits < r.mustHit) {
                        failures.add(label + " dir " + java.util.Arrays.toString(d) + ": " + r.hits + " hits < "
                                     + r.mustHit);
                    }
                }
                float bound = LEAF + 2.5f * sphere.pitch;
                System.out.printf("REAL BUILD %s: %d nodes, %d leaves, %d contour ints; %d rays through the sphere (%d required), %d "
                                  + "hits, farthest hit %.4f from the surface (bound %.4f)%n", label, data.nodeCount(),
                                  data.leafCount(), data.contourCount(), totalAnalytic, totalMust, totalHits, worst, bound);
                assertTrue(totalHits >= 0.9 * totalAnalytic, label + ": " + totalHits + " hits for " + totalAnalytic
                                                             + " rays through the sphere");
                assertTrue(worst <= bound, label + ": a hit " + worst + " from the surface, bound " + bound);
            }
        }
        assertTrue(failures.isEmpty(), String.join("; ", failures));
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
    void theDepthIsLoweredToWhatTheGridResolvesAndTheReportSaysSo() throws Exception {
        assertEquals(4, ESVTBuildMode.effectiveDepth(12, 40));
        assertEquals(5, ESVTBuildMode.effectiveDepth(12, 64));
        assertEquals(7, ESVTBuildMode.effectiveDepth(12, 256));
        assertEquals(1, ESVTBuildMode.effectiveDepth(12, 2));
        assertEquals(3, ESVTBuildMode.effectiveDepth(3, 256), "a lower request is used as given");
        var mesh = ModelFixtures.sphere();
        var f = ModelFixtures.writeObj(dir.resolve("s.obj"), mesh);
        var built = build(f, GRID, DEPTH, false);
        assertEquals(0, built.exit, built.output);
        assertTrue(built.output.contains("Depth 12 reduced to 4"), built.output);
        assertEquals(USED_DEPTH, read(built.file).maxDepth(), "the tree is built to the lowered depth");
    }

    @Test
    void aLowerRequestedDepthIsUsedAsGivenAndMergesVoxels() throws Exception {
        var f = ModelFixtures.writeObj(dir.resolve("s.obj"), ModelFixtures.sphere());
        var built = build(f, GRID, 2, false);
        assertEquals(0, built.exit, built.output);
        assertFalse(built.output.contains("reduced"), built.output);
        assertTrue(built.output.contains("Voxels sharing a leaf"), built.output);
        assertEquals(2, read(built.file).maxDepth());
    }

    @Test
    void aVoxelFileIgnoresTheGridResolutionAndSaysSo() throws Exception {
        var inputs = sphereInputs();
        var built = build(inputs.get("sphere.binvox"), 512, DEPTH, false);
        assertEquals(0, built.exit, built.output);
        assertTrue(built.output.contains("--grid-resolution does not apply"), built.output);
    }
}
