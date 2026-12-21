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
package com.hellblazer.luciferase.esvo.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.esvo.core.ESVORay;
import com.hellblazer.luciferase.esvo.core.ESVOTraversal;
import com.hellblazer.luciferase.render.model.ModelFixtures;
import com.hellblazer.luciferase.render.model.TriangleVoxelizer;

/**
 * The ESVO {@code build} mode builds for real (Luciferase-r8jrw): from each of the four formats it writes an octree
 * that rays along z hit where a sphere's silhouette is and miss outside it. The old mode wrote nodes made from the
 * triangle count.
 */
@Timeout(300)
class ESVORealBuildTest {

    static final int LEVELS = 6;       // grid 64: the sphere spans the whole unit cube
    static final int GRID = 1 << LEVELS;

    @TempDir
    Path dir;

    private record Run(int exit, String stdout, String stderr) {
    }

    private Run build(Path input, Path output, int levels) {
        var config = new ESVOCommandLine.Config();
        config.inputFile = input.toString();
        config.outputFile = output.toString();
        config.numLevels = levels;
        config.buildContours = false;
        config.maxThreads = 1;
        var oldOut = System.out;
        var oldErr = System.err;
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
            int code = ESVOBuildMode.build(config, Clock.system());
            return new Run(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
        } finally {
            System.setOut(oldOut);
            System.setErr(oldErr);
        }
    }

    private Map<String, Path> inputs() throws Exception {
        var mesh = ModelFixtures.sphere();
        var m = new LinkedHashMap<String, Path>();
        m.put("sphere.obj", ModelFixtures.writeObj(dir.resolve("sphere.obj"), mesh));
        m.put("sphere-ascii.ply", ModelFixtures.writePlyAscii(dir.resolve("sphere-ascii.ply"), mesh));
        m.put("sphere-bin.ply", ModelFixtures.writePlyBinary(dir.resolve("sphere-bin.ply"), mesh));
        var voxels = TriangleVoxelizer.voxelize(mesh, GRID, dir.resolve("sphere.obj")).voxels();
        Files.write(dir.resolve("sphere.binvox"), ModelFixtures.binvox(GRID, 2, voxels));
        m.put("sphere.binvox", dir.resolve("sphere.binvox"));
        var xyz = voxels.stream().map(p -> new int[] {p.x, p.y, p.z}).toArray(int[][]::new);
        m.put("sphere.vox", new ModelFixtures.Vox(150).model(GRID, GRID, GRID, xyz).write(dir.resolve("sphere.vox")));
        return m;
    }

    private static boolean hit(ESVOTraversal.Tree tree, float x, float y) {
        return ESVOTraversal.castRay(new ESVORay(x, y, -1.0f, 0.0f, 0.0f, 2.0f), tree).hit;
    }

    @Test
    void eachFormatBuildsAnOctreeWhoseRaysHitInsideTheSilhouetteAndMissOutside() throws Exception {
        float cell = 1.0f / GRID;
        for (var e : inputs().entrySet()) {
            var out = dir.resolve(e.getKey() + ".esvo");
            var run = build(e.getValue(), out, LEVELS);
            assertEquals(0, run.exit, e.getKey() + ": " + run.stdout + run.stderr);
            assertTrue(Files.size(out) > 100, e.getKey());
            var tree = ESVOBenchmarkMode.loadOctree(out.toString());

            int inside = 0, insideHits = 0, outside = 0, outsideHits = 0;
            int n = 64;
            for (int i = 0; i < n; i++) {
                for (int j = 0; j < n; j++) {
                    float x = (i + 0.5f) / n, y = (j + 0.5f) / n;
                    float perp = (float) Math.hypot(x - 0.5f, y - 0.5f);
                    // the sphere has radius 0.5 (it spans the cube); the shell is a voxel thick
                    if (perp <= 0.5f - 1.5f * cell) {
                        inside++;
                        if (hit(tree, x, y)) {
                            insideHits++;
                        }
                    } else if (perp > 0.5f + 1.5f * cell) {
                        outside++;
                        if (hit(tree, x, y)) {
                            outsideHits++;
                        }
                    }
                }
            }
            System.out.printf("ESVO BUILD %s: %d of %d rays inside the silhouette hit, %d of %d outside hit%n",
                              e.getKey(), insideHits, inside, outsideHits, outside);
            assertTrue(inside > 2500, e.getKey());
            assertEquals(inside, insideHits, e.getKey() + ": every ray through the sphere hits");
            assertEquals(0, outsideHits, e.getKey() + ": no ray outside the silhouette hits");
        }
    }

    @Test
    void theFourFormatsGiveTheSameNodeCount() throws Exception {
        var counts = new LinkedHashMap<String, Long>();
        for (var e : inputs().entrySet()) {
            var out = dir.resolve(e.getKey() + ".esvo");
            assertEquals(0, build(e.getValue(), out, LEVELS).exit);
            counts.put(e.getKey(), new com.hellblazer.luciferase.esvo.io.ESVODeserializer().deserialize(out)
                                                                                               .nodeCount() * 1L);
        }
        long ref = counts.get("sphere.obj");
        for (var e : counts.entrySet()) {
            assertEquals(ref, e.getValue().longValue(), e.getKey() + " against the OBJ: " + counts);
        }
    }

    @Test
    void aLowLevelCountMergesVoxelsAndSaysSo() throws Exception {
        var out = dir.resolve("coarse.esvo");
        var run = build(inputs().get("sphere.binvox"), out, 3);
        assertEquals(0, run.exit, run.stdout + run.stderr);
        assertTrue(run.stdout.contains("Voxels sharing a cell"), run.stdout);
        assertTrue(Files.exists(out));
    }

    @Test
    void failuresExitNonZeroAndWriteNothing() throws Exception {
        var stl = Files.writeString(dir.resolve("m.stl"), "solid x\nendsolid x\n");
        var empty = Files.writeString(dir.resolve("none.obj"), "v 0 0 0\nv 1 0 0\nv 0 1 0\n");
        var bad = Files.writeString(dir.resolve("bad.obj"), "v 0 0 0\nv 1 0 0\nv 0 1 0\nf 1 2 7\n");
        var cut = Files.write(dir.resolve("cut.binvox"), "#binvox 1\ndim 4 4 4\ndata\n".getBytes());
        for (var f : new Path[] {stl, empty, bad, cut, dir.resolve("absent.obj")}) {
            var out = dir.resolve(f.getFileName() + ".esvo");
            var run = build(f, out, LEVELS);
            assertEquals(1, run.exit, f + ": " + run.stdout + run.stderr);
            assertFalse(Files.exists(out), f + ": no output file");
        }
        assertTrue(build(bad, dir.resolve("b.esvo"), LEVELS).stderr.contains("bad.obj"), "the message names the file");
    }

    @Test
    void theTreeCheckFindsAnOrphanedNode() {
        var data = new com.hellblazer.luciferase.esvo.core.ESVOOctreeData(1024);
        // root with no children, plus a node nobody points at
        data.setNode(0, new com.hellblazer.luciferase.esvo.core.ESVONodeUnified((byte) 0, (byte) 0, false, 0, (byte) 0, 0));
        data.setNode(1, new com.hellblazer.luciferase.esvo.core.ESVONodeUnified((byte) 0, (byte) 0, false, 0, (byte) 0, 0));
        var problem = ESVOBuildMode.checkTree(data);
        assertTrue(problem != null && problem.contains("not reached"), String.valueOf(problem));
    }
}
