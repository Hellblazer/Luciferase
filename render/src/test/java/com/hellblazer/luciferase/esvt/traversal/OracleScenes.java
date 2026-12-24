// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.traversal;

import com.hellblazer.luciferase.esvt.builder.ESVTBuilder;
import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.inspect.InspectionRays;
import com.hellblazer.luciferase.esvt.inspect.SeededScene;

import java.io.IOException;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * The three uncontoured scenes the reader is compared with {@link BruteForceOracle} on, the ray sets cast at them, and
 * which of those rays the reader before these changes (main at e5d32c8b8) answered wrongly.
 */
final class OracleScenes {

    record Scene(String name, ESVTData data, BruteForceOracle oracle) {
    }

    /** Rays per class of grid-plane rays and per scene. */
    static final int GRID_RAYS = 6000;
    /** Rays per angle and scene of the near-edge-on rays. */
    static final int EDGE_RAYS = 4000;
    /** The angles to the face's plane of the near-edge-on rays, radians. */
    static final double[] ANGLES = { 1e-3, 3e-4, 1e-4, 3e-5, 1e-5, 3e-6 };

    private OracleScenes() {
    }

    static List<Scene> scenes() {
        return List.of(scene("spheres d5", "spheres", 11, 32, 5, 4), scene("scatter d5", "scatter", 11, 32, 5, 2000),
                       scene("scatter d8", "scatter", 5, 256, 8, 3000));
    }

    private static Scene scene(String name, String type, long seed, int grid, int depth, int count) {
        var data = new ESVTBuilder(ESVTBuilder.NO_CONTOURS)
        .buildFromVoxels(SeededScene.voxels(type, seed, grid, count), depth, grid);
        return new Scene(name, data, BruteForceOracle.of(data));
    }

    static float[] gridRays(String kind, Scene scene) {
        return switch (kind) {
            case "grazing" -> InspectionRays.grazing(1, GRID_RAYS);
            case "lattice" -> AxisRays.alongAxes(2, GRID_RAYS, 1 << Math.min(6, scene.data().maxDepth()));
            case "sloped" -> AxisRays.inGridPlanes(4, GRID_RAYS);
            default -> throw new IllegalArgumentException(kind);
        };
    }

    /** The near-edge-on rays of all the angles, one angle after another. */
    static float[] edgeOnRays(Scene scene) {
        var all = new float[6 * EDGE_RAYS * ANGLES.length];
        for (int a = 0; a < ANGLES.length; a++) {
            var rays = EdgeOnRays.at(scene.oracle(), ANGLES[a], EDGE_RAYS, 100 + a);
            System.arraycopy(rays, 0, all, a * rays.length, rays.length);
        }
        return all;
    }

    /** Rays per scene aimed at leaf vertices. */
    static final int VERTEX_RAYS = 6000;

    /** Rays at leaf vertices from around the model, one in eight straight along an axis. */
    static float[] vertexRays(BruteForceOracle oracle) {
        var random = new Random(5);
        var rays = new float[6 * VERTEX_RAYS];
        for (int i = 0; i < VERTEX_RAYS; i++) {
            var vertex = oracle.vertex(random.nextInt(oracle.leafCount()), random.nextInt(4));
            var origin = new double[] { random.nextFloat() * 4 - 1.5, random.nextFloat() * 4 - 1.5,
                                        random.nextFloat() * 4 - 1.5 };
            // one in eight from straight along an axis of the vertex, through the edges that end there
            if (i % 8 == 7) {
                int axis = random.nextInt(3);
                for (int a = 0; a < 3; a++) {
                    origin[a] = a == axis ? -1 : vertex[a];
                }
            }
            AxisRays.aim(rays, i, origin, new double[] { vertex[0], vertex[1], vertex[2] });
        }
        return rays;
    }

    static double cast(ESVTData data, float[] rays, int index) {
        int at = 6 * index;
        var result = new ESVTTraversal().castRay(
        new ESVTRay(rays[at], rays[at + 1], rays[at + 2], rays[at + 3], rays[at + 4], rays[at + 5]), data.nodes(),
        data.hasContours() ? data.contours() : null, data.hasFarPointers() ? data.farPointers() : null, 0);
        return result.hit ? result.t : Double.POSITIVE_INFINITY;
    }

    /** Two distances that agree: the distances are about 2, where a float step is 2.4e-7. */
    static boolean same(double reader, double exact) {
        return Double.isInfinite(exact) ? Double.isInfinite(reader) : Math.abs(reader - exact) <= 2e-6;
    }

    /** The rays of each set that main answered other than {@link BruteForceOracle}, keyed "kind, scene". */
    static Map<String, BitSet> mainWrong() throws IOException {
        var sets = new HashMap<String, BitSet>();
        try (var in = OracleScenes.class.getResourceAsStream("/esvt/main-wrong-rays.txt")) {
            for (var line : new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).split("\n")) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                int at = line.lastIndexOf(' ');
                sets.put(line.substring(0, at), BitSet.valueOf(java.util.Base64.getDecoder().decode(line.substring(at + 1))));
            }
        }
        return sets;
    }
}
