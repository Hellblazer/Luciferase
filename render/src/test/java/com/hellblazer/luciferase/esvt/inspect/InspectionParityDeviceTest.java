// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.inspect;

import com.hellblazer.luciferase.esvt.builder.ESVTBuilder;
import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.gpu.ESVTOpenCLRenderer;
import com.hellblazer.luciferase.esvt.traversal.AxisRays;
import com.hellblazer.luciferase.esvt.traversal.BruteForceOracle;
import com.hellblazer.luciferase.esvt.traversal.EdgeOnRays;
import com.hellblazer.luciferase.esvt.traversal.ESVTTraversalSink;
import com.hellblazer.luciferase.esvt.traversal.ParallelSlabRays;
import com.hellblazer.luciferase.esvt.traversal.ScatteredLeafTree;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The OpenCL kernel against the CPU reader on the same rays. Not run in CI (no GPU). Asked for with RUN_GPU_TESTS=true
 * it runs or fails: a host where no device opens is not a pass.
 */
@EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true")
class InspectionParityDeviceTest {

    private static final Logger log = LoggerFactory.getLogger(InspectionParityDeviceTest.class);

    private final RayParity parity = new RayParity(new OpenCLParityDevice());

    @BeforeAll
    static void aDeviceOpens() {
        assertTrue(ESVTOpenCLRenderer.isOpenCLAvailable(), "RUN_GPU_TESTS=true and no OpenCL device");
    }

    private static ESVTData scene(String type, long seed, int grid, int depth, int count, boolean contoured) {
        var builder = contoured ? new ESVTBuilder() : new ESVTBuilder(ESVTBuilder.NO_CONTOURS);
        return builder.buildFromVoxels(SeededScene.voxels(type, seed, grid, count), depth, grid);
    }

    /** Compare, log, and add the line to {@code failures} if any ray differs. */
    private InspectionResult.Parity compare(String name, ESVTData data, float[] rays, int leastHits,
                                            List<String> failures) {
        var result = parity.compare(data, rays, name, 5);
        var line = name + " on " + result.device() + ": rays " + result.rays() + ", CPU hits " + result.cpuHits()
                   + ", device hits " + result.deviceHits() + ", hit/miss " + result.hitMissMismatches() + ", distance "
                   + result.distanceMismatches() + ", point " + result.pointMismatches() + ", normal "
                   + result.normalMismatches() + " of " + result.normalsCompared() + ", worst distance "
                   + result.worstDistanceDifference() + ", worst point " + result.worstPointDifference()
                   + ", worst normal " + result.worstNormalDifference();
        log.info("PARITY {}", line);
        for (var mismatch : result.firstMismatches()) {
            log.info("  ray {} {}: {} CPU {} device {}", mismatch.ray(), mismatch.kind(), mismatch.input(),
                     mismatch.cpu(), mismatch.device());
        }
        assertTrue(result.cpuHits() >= leastHits, "too few hits to compare: " + line);
        if (result.mismatches() != 0) {
            failures.add(line);
        }
        return result;
    }

    @Test
    void theKernelAnswersTheSeededRaysAsTheCpuReaderDoes() {
        var failures = new ArrayList<String>();
        for (var type : new String[] { "spheres", "scatter" }) {
            for (var contoured : new boolean[] { false, true }) {
                var data = scene(type, 11, 32, 5, type.equals("spheres") ? 4 : 2000, contoured);
                var result = compare(type + (contoured ? " contoured" : " plain"), data,
                                     InspectionRays.seeded(7, 20_000), 2000, failures);
                if (contoured && type.equals("spheres")) {
                    assertTrue(result.normalsCompared() > 200, "normals compared: " + result.normalsCompared());
                }
            }
        }
        assertTrue(failures.isEmpty(), String.join("; ", failures));
    }

    /** Rays in grid planes: what a ray touches there is decided by the last places of the triangle test. */
    @Test
    void theKernelAnswersTheGrazingRaysAsTheCpuReaderDoes() {
        var failures = new ArrayList<String>();
        var shallow = scene("spheres", 11, 32, 5, 4, true);
        compare("grazing depth 5", shallow, InspectionRays.grazing(1, 50_000), 5000, failures);
        compare("grazing depth 8", scene("spheres", 23, 128, 8, 4, true), InspectionRays.grazing(1, 50_000), 3000,
                failures);
        compare("grazing scatter", scene("scatter", 11, 32, 5, 2000, false), InspectionRays.grazing(1, 50_000), 20_000,
                failures);
        // the two rays that showed it: one along an edge in a grid plane, one past an edge at depth 8
        compare("reproducer depth 5", shallow,
                new float[] { -1.75f, 0.5625f, -1.46875f, 0.70710677f, 0f, 0.70710677f }, 1, failures);
        var seeded = InspectionRays.seeded(2, 100_000);
        compare("reproducer depth 8", scene("spheres", 23, 128, 8, 4, true),
                java.util.Arrays.copyOfRange(seeded, 82142 * 6, 82143 * 6), 1, failures);
        assertTrue(failures.isEmpty(), String.join("; ", failures));
    }

    /** Cameras farther than 2 from the cube: the kernel and the CPU reader move each ray before they traverse. */
    @Test
    void theKernelAnswersAsTheCpuReaderDoesFromRaysItMovesFirst() {
        var failures = new ArrayList<String>();
        var data = scene("spheres", 11, 32, 5, 4, true);
        // about 4 from the cube, where the distance is still compared to 1e-5, and 100 from it
        var near = camera(new Point3f(3.1f, 2.9f, 3.6f), 16f);
        var far = camera(new Point3f(58.5f, 52.5f, 70.5f), 0.8f);
        for (var rays : List.of(near, far)) {
            var steps = new CpuCaster(data).steps(rays, 64 * 128 + 64);
            assertTrue(steps.stream().anyMatch(s -> s.event() == ESVTTraversalSink.Event.RAY_REORIGINED),
                       "the ray through the middle of the frame is not moved");
        }
        compare("camera 4 away", data, near, 500, failures);
        compare("camera 100 away", data, far, 1000, failures);
        assertTrue(failures.isEmpty(), String.join("; ", failures));
    }

    private static float[] camera(Point3f eye, float fovDegrees) {
        var rays = new float[128 * 128 * 6];
        for (int y = 0; y < 128; y++) {
            for (int x = 0; x < 128; x++) {
                var ray = InspectionRays.pixel(eye, new Point3f(0.5f, 0.5f, 0.5f), fovDegrees, 128, 128, x, y);
                System.arraycopy(ray, 0, rays, (y * 128 + x) * 6, 6);
            }
        }
        return rays;
    }

    /** Leaves at every depth of the format, where the kernel's triangle test must keep what the CPU reader's keeps. */
    @Test
    void theKernelHitsLeavesAtEveryDepth() {
        var failures = new ArrayList<String>();
        for (int depth = 5; depth <= 21; depth++) {
            var tree = ScatteredLeafTree.of(depth, 200, 100 + depth);
            var result = compare("leaf centroids depth " + depth, tree.data(), tree.centroidRays(depth), 1, failures);
            if (result.deviceHits() != tree.leaves().size()) {
                failures.add("depth " + depth + ": " + result.deviceHits() + " of " + tree.leaves().size()
                             + " centroid rays hit on the device");
            }
        }
        assertTrue(failures.isEmpty(), String.join("; ", failures));
    }

    /** Rays with a zero direction component, which neither reader may rewrite. */
    @Test
    void theKernelAnswersRaysWithZeroComponentsAsTheCpuReaderDoes() {
        var failures = new ArrayList<String>();
        var shallow = scene("spheres", 11, 32, 5, 4, false);
        var fine = scene("scatter", 5, 256, 8, 3000, false);
        for (var data : List.of(shallow, fine)) {
            var name = " depth " + data.maxDepth();
            compare("axis on the lattice" + name, data, AxisRays.alongAxes(2, 20_000, 1 << Math.min(6, data.maxDepth())),
                    1000, failures);
            compare("axis" + name, data, AxisRays.alongAxes(3, 20_000, 0), 1000, failures);
            compare("sloped in plane" + name, data, AxisRays.inGridPlanes(4, 20_000), 1000, failures);
        }
        // negative zeros, which the grazing rays never carry
        var rays = InspectionRays.grazing(6, 20_000);
        for (int i = 0; i < rays.length; i++) {
            if (i % 6 >= 3 && rays[i] == 0f) {
                rays[i] = -0f;
            }
        }
        compare("grazing with negative zeros", shallow, rays, 1000, failures);
        assertTrue(failures.isEmpty(), String.join("; ", failures));
    }

    /**
     * What the tetrahedron test does beyond four triangle tests, each against rays that need it: the second look at a
     * nearly edge-on face, the origin asked about first, a clip slab the ray is parallel to, a small cell tested from
     * beside it, and faces a few leaf edges ahead.
     */
    @Test
    void theKernelAnswersEdgeOnInsideParallelAndDeepRaysAsTheCpuReaderDoes() {
        var failures = new ArrayList<String>();
        for (var data : List.of(scene("spheres", 11, 32, 5, 4, false), scene("scatter", 5, 256, 8, 3000, false))) {
            var oracle = BruteForceOracle.of(data);
            var name = " depth " + data.maxDepth();
            for (double angle : new double[] { 1e-3, 1e-4, 1e-5, 3e-6 }) {
                compare("edge-on " + angle + name, data, EdgeOnRays.at(oracle, angle, 10_000, 11), 1000, failures);
            }
            compare("from inside at an edge" + name, data, AxisRays.fromInsideAtEdges(oracle, 9, 10_000), 10_000,
                    failures);
        }
        var contoured = scene("spheres", 11, 32, 5, 4, true);
        compare("parallel to a clip slab", contoured, ParallelSlabRays.of(BruteForceOracle.of(contoured)), 100, failures);
        for (int depth : new int[] { 13, 16, 19, 21 }) {
            var tree = ScatteredLeafTree.of(depth, 200, 1000 * depth);
            var oracle = BruteForceOracle.of(tree.data());
            for (double angle : new double[] { 0, 0.01, 0.3 }) {
                compare("face " + angle + " depth " + depth, tree.data(), EdgeOnRays.at(oracle, angle, 1000, 7), 1,
                        failures);
            }
            var near = new float[6 * tree.leaves().size()];
            var random = new java.util.Random(depth);
            for (int i = 0; i < tree.leaves().size(); i++) {
                var target = tree.centroid(i);
                double x = random.nextGaussian(), y = random.nextGaussian(), z = random.nextGaussian();
                double back = 16 * Math.scalb(1.0, -depth) / Math.sqrt(x * x + y * y + z * z);
                AxisRays.aim(near, i, new double[] { (float) (target[0] + back * x), (float) (target[1] + back * y),
                                                     (float) (target[2] + back * z) }, target);
            }
            compare("16 edges away depth " + depth, tree.data(), near, tree.leaves().size(), failures);
        }
        assertTrue(failures.isEmpty(), String.join("; ", failures));
    }

    /**
     * One dispatch after another: an Apple M5 Pro (macOS 27.0.1) answered some rays wrongly in some dispatches only,
     * clustered in blocks of 32 consecutive work items (Luciferase-8znoq.73). The kernel that read the visit order late
     * showed it more with seeded rays than with edge-on ones. One that also took the parent type from the node in hand
     * showed it with edge-on rays, in about 1 dispatch of 200. The two sets take turns, so a dispatch that does not run leaves the answers to
     * the other set.
     */
    @Test
    void theKernelAnswersAsTheCpuReaderDoesInEveryDispatch() {
        int rows = 156, count = 64 * rows;
        var data = scene("spheres", 11, 32, 5, 4, false);
        var names = new String[] { "edge-on", "seeded" };
        var rays = new float[][] { EdgeOnRays.at(BruteForceOracle.of(data), 1e-4, count, 11),
                                   InspectionRays.seeded(7, count) };
        var leastHits = new int[] { 9000, 1000 };
        var expected = new float[2][count];
        var reader = new CpuCaster(data);
        for (int set = 0; set < 2; set++) {
            int hits = 0;
            for (int i = 0; i < count; i++) {
                var hit = reader.cast(rays[set], i);
                expected[set][i] = hit.hit() ? hit.distance() : -1f;
                hits += hit.hit() ? 1 : 0;
            }
            assertTrue(hits > leastHits[set], "too few " + names[set] + " hits to compare: " + hits);
        }
        assertTrue(wrongRays(expected[0], expected[1]).size() > 1000, "the two sets have the same answers");
        try (var renderer = new ESVTOpenCLRenderer(64, rows)) {
            renderer.initialize();
            renderer.uploadData(data);
            for (int dispatch = 0; dispatch < 1200; dispatch++) {
                int set = dispatch % 2;
                renderer.traceRays(rays[set]);
                var results = renderer.hitResults();
                var normals = renderer.hitNormals();
                var actual = new float[count];
                for (int i = 0; i < count; i++) {
                    actual[i] = normals[i * 4 + 3] > 0.5f ? results[i * 4 + 3] : -1f;
                }
                var wrong = wrongRays(expected[set], actual);
                assertTrue(wrong.isEmpty(), "dispatch " + dispatch + ", " + names[set] + " rays, " + wrong.size()
                                            + " wrong, -1 is a miss: " + wrong.subList(0, Math.min(5, wrong.size())));
            }
        }
    }

    private static List<String> wrongRays(float[] expected, float[] actual) {
        var wrong = new ArrayList<String>();
        for (int i = 0; i < expected.length; i++) {
            if (!(Math.abs(actual[i] - expected[i]) <= RayParity.distanceTolerance(expected[i]))) {
                wrong.add("ray " + i + ": CPU " + expected[i] + " device " + actual[i]);
            }
        }
        return wrong;
    }

    @Test
    void theResultsCannotBeReadOnceTheRendererIsClosed() {
        var renderer = new ESVTOpenCLRenderer(64, 1);
        renderer.initialize();
        renderer.uploadData(scene("spheres", 11, 32, 5, 4, true));
        renderer.traceRays(InspectionRays.seeded(1, 64));
        assertEquals(256, renderer.hitResults().length);
        renderer.close();
        assertThrows(IllegalStateException.class, renderer::hitResults);
        assertThrows(IllegalStateException.class, renderer::hitNormals);
    }
}
