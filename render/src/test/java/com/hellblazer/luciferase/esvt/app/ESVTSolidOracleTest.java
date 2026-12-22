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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import com.hellblazer.luciferase.esvt.builder.ESVTBuilder;
import com.hellblazer.luciferase.esvt.io.ESVTDeserializer;
import com.hellblazer.luciferase.esvt.traversal.ESVTRay;
import com.hellblazer.luciferase.esvt.traversal.ESVTTraversal;
import com.hellblazer.luciferase.render.model.SolidOracle;

/**
 * An asymmetric solid through every input format and the {@code build} command, against hits computed by hand from the
 * stated mapping (Luciferase-r8jrw). The mapping is the one the README states: the grid, a cube whose side is the
 * longest side of the model, fills {@code [0.1, 0.9]} of the cube, and the model sits at the grid's low corner on
 * every axis (it is scaled uniformly and not centred on its shorter axes). The solid of {@link SolidOracle} has
 * extents 10, 8, 4 units, so 0.08 of the cube per unit and every axis starts at 0.1: world coordinate {@code w} is
 * {@code 0.1 + 0.08 w} on each axis. No call of {@code ESVTBuilder.voxelFrame} is used here.
 *
 * <p>A voxel file holds the solid as stored, so a hit lies within one leaf of the stored face; the mesh inputs are a
 * shell voxelized at grid 40 (0.02 of the cube per voxel), so a hit lies within a leaf and a voxel of the face. The
 * rays are the 24 of {@link SolidOracle#rays()}, along all three axes in both directions, 0.5 units or more from any
 * region edge.
 */
@Timeout(300)
class ESVTSolidOracleTest {

    private static final int DEPTH = 6;
    private static final int GRID = 40;
    private static final double LEAF = 1.0 / (1 << DEPTH);
    private static final double CUBE_PER_UNIT = 0.08;

    @TempDir
    Path dir;

    /** The cube coordinate of world coordinate {@code w} on axis {@code a}, from the stated mapping. */
    private static double cube(int a, double w) {
        return 0.1 + w * CUBE_PER_UNIT;
    }

    private com.hellblazer.luciferase.esvt.core.ESVTData build(Path input, String name) throws IOException {
        var config = new ESVTCommandLine.Config();
        config.inputFile = input.toString();
        var out = dir.resolve(name + ".esvt");
        config.outputFile = out.toString();
        config.gridResolution = GRID;
        config.maxDepth = DEPTH;
        config.buildContours = false;
        var bytes = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        int exit = new ESVTBuildMode(config, new PrintStream(bytes, true, StandardCharsets.UTF_8),
                                     new PrintStream(err, true, StandardCharsets.UTF_8),
                                     com.hellblazer.luciferase.common.time.Clock.system(),
                                     ESVTBuilder.DEFAULT_MAX_LEAVES).execute();
        assertEquals(0, exit, name + ": " + bytes + err);
        try (var in = new ESVTDeserializer()) {
            return in.deserialize(out);
        }
    }

    @Test
    void everyInputGivesTheSolidWhereTheHandComputedRaysSayItIs() throws Exception {
        var failures = new ArrayList<String>();
        int cases = 0, hits = 0, misses = 0;
        var tr = new ESVTTraversal();
        for (var e : SolidOracle.inputs(dir).entrySet()) {
            boolean mesh = e.getKey().endsWith(".obj") || e.getKey().endsWith(".ply");
            double tol = LEAF + (mesh ? 0.02 : 0) + 1e-3;
            var data = build(e.getValue(), e.getKey());
            for (var ray : SolidOracle.rays()) {
                int a = ray.axis();
                int pa = a == 0 ? 1 : 0, qa = a == 2 ? 1 : 2;
                if (a == 1) {
                    pa = 0;
                    qa = 2;
                }
                double[] o = new double[3];
                o[pa] = cube(pa, ray.p());
                o[qa] = cube(qa, ray.q());
                o[a] = ray.positive() ? -0.5 : 1.5;
                float[] d = new float[3];
                d[a] = ray.positive() ? 1 : -1;
                var r = tr.castRay(new ESVTRay((float) o[0], (float) o[1], (float) o[2], d[0], d[1], d[2]),
                                   data.nodes(), null, data.farPointers(), 0);
                cases++;
                double[] hit = {r.x, r.y, r.z};
                if (ray.hits()) {
                    hits++;
                    if (!r.hit) {
                        failures.add(e.getKey() + ": " + ray + ": no hit");
                    } else if (Math.abs(hit[a] - cube(a, ray.at())) > tol) {
                        failures.add(e.getKey() + ": " + ray + ": hit at " + hit[a] + ", expected "
                                     + cube(a, ray.at()) + " within " + tol);
                    }
                } else {
                    misses++;
                    if (r.hit) {
                        failures.add(e.getKey() + ": " + ray + ": hit at " + hit[a]);
                    }
                }
            }
        }
        System.out.printf("ESVT SOLID: %d rays (%d must hit, %d must miss) over 6 inputs, %d disagreements%n", cases,
                          hits, misses, failures.size());
        assertTrue(failures.isEmpty(), String.join("\n", failures));
        assertEquals(6 * SolidOracle.rays().size(), cases);
        assertTrue(hits >= 6 * 12 && misses >= 6 * 6, "both answers are exercised: " + hits + ", " + misses);
    }
}
