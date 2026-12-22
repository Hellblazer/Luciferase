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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.esvo.core.ESVORay;
import com.hellblazer.luciferase.esvo.core.ESVOTraversal;
import com.hellblazer.luciferase.render.model.SolidOracle;

/**
 * The asymmetric solid of {@link SolidOracle} through every input format and the ESVO {@code build} mode, against
 * hits computed by hand (Luciferase-r8jrw). The ESVO mapping is the simplest of the two builders': voxel
 * {@code (i, j, k)} is the box {@code [i, i + 1] / 2^depth} on each axis, from the corner of the unit cube, with no
 * centring and no scaling. A voxel file of 10 x 8 x 4 voxels builds at depth 4 (16 cells), so world unit {@code w} is
 * {@code w / 16}. A mesh is voxelized at {@code 2^6 = 64} voxels along its longest side (10 units), so {@code w} is
 * {@code w / 10}, and a hit lies within one voxel of the stored face.
 */
@Timeout(300)
class ESVOSolidOracleTest {

    private static final int LEVELS = 6;

    @TempDir
    Path dir;

    @Test
    void everyInputGivesTheSolidWhereTheHandComputedRaysSayItIs() throws Exception {
        var failures = new ArrayList<String>();
        int cases = 0, hits = 0, misses = 0;
        for (var e : SolidOracle.inputs(dir).entrySet()) {
            boolean mesh = e.getKey().endsWith(".obj") || e.getKey().endsWith(".ply");
            double perUnit = mesh ? 1.0 / 10 : 1.0 / 16;
            double tol = (mesh ? 1.0 / 64 : 0) + 1e-3;
            var out = dir.resolve(e.getKey() + ".esvo");
            var config = new ESVOCommandLine.Config();
            config.inputFile = e.getValue().toString();
            config.outputFile = out.toString();
            config.numLevels = LEVELS;
            config.buildContours = false;
            config.maxThreads = 1;
            var text = new ByteArrayOutputStream();
            var stream = new PrintStream(text, true, StandardCharsets.UTF_8);
            assertEquals(0, ESVOBuildMode.build(config, Clock.system(), stream, stream), e.getKey() + ": " + text);
            var tree = ESVOBenchmarkMode.loadOctree(out.toString());
            for (var ray : SolidOracle.rays()) {
                int a = ray.axis();
                int pa = a == 0 ? 1 : 0, qa = a == 2 ? 1 : 2;
                if (a == 1) {
                    pa = 0;
                    qa = 2;
                }
                float[] o = new float[3], d = new float[3];
                o[pa] = (float) (ray.p() * perUnit);
                o[qa] = (float) (ray.q() * perUnit);
                o[a] = ray.positive() ? -1f : 2f;
                d[a] = ray.positive() ? 2f : -2f;
                var r = ESVOTraversal.castRay(new ESVORay(o[0], o[1], o[2], d[0], d[1], d[2]), tree);
                cases++;
                double[] hit = {r.x, r.y, r.z};
                if (ray.hits()) {
                    hits++;
                    if (!r.hit) {
                        failures.add(e.getKey() + ": " + ray + ": no hit");
                    } else if (Math.abs(hit[a] - ray.at() * perUnit) > tol) {
                        failures.add(e.getKey() + ": " + ray + ": hit at " + hit[a] + ", expected "
                                     + ray.at() * perUnit + " within " + tol);
                    }
                } else {
                    misses++;
                    if (r.hit) {
                        failures.add(e.getKey() + ": " + ray + ": hit at " + hit[a]);
                    }
                }
            }
        }
        System.out.printf("ESVO SOLID: %d rays (%d must hit, %d must miss) over 6 inputs, %d disagreements%n", cases,
                          hits, misses, failures.size());
        assertTrue(failures.isEmpty(), String.join("\n", failures));
        assertEquals(6 * SolidOracle.rays().size(), cases);
    }
}
