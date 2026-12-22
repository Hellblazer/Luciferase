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
package com.hellblazer.luciferase.esvt.gpu;

import com.hellblazer.luciferase.esvt.builder.ContourFixtures;
import com.hellblazer.luciferase.esvt.builder.ESVTBuilder;
import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.traversal.ESVTRay;
import com.hellblazer.luciferase.esvt.traversal.ESVTResult;
import com.hellblazer.luciferase.esvt.traversal.ESVTTraversal;
import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import javax.vecmath.Matrix4f;
import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import javax.vecmath.Vector4f;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * GPU/CPU Cross-Validation Tests for ESVT ray traversal.
 *
 * <p>Validates that GPU (OpenCL) and CPU (ESVTTraversal) produce identical
 * ray traversal results within FP32 tolerance.
 *
 * <p>Run with: {@code RUN_GPU_TESTS=true ../mvnw test -Dtest=ESVTGPUCPUParityTest}
 *
 * @author hal.hildebrand
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true")
class ESVTGPUCPUParityTest {

    /** Tolerance for floating-point comparison */
    private static final float TOLERANCE = 1e-4f;

    /** Required accuracy threshold (95% matching rays) */
    private static final double ACCURACY_THRESHOLD = 0.95;

    /** Frame size for testing (64x64 = 4096 rays) */
    private static final int FRAME_SIZE = 64;

    private ESVTData testData;
    private boolean openclAvailable;

    @BeforeAll
    void setup() {
        openclAvailable = ESVTOpenCLRenderer.isOpenCLAvailable();
        System.out.println("OpenCL available: " + openclAvailable);

        if (openclAvailable) {
            // Create test ESVT data - sphere at depth 6 for good resolution
            testData = createTestSphere(6);
            System.out.println("Created test data with " + testData.nodes().length + " nodes");
        }
    }

    @Test
    @DisplayName("Basic GPU/CPU parity - single camera angle")
    void testBasicParity() {
        Assumptions.assumeTrue(openclAvailable, "OpenCL not available");

        var cameraPos = new Vector3f(2.0f, 2.0f, 2.0f);
        var lookAt = new Vector3f(0.5f, 0.5f, 0.5f);
        float fov = 60.0f;

        var result = runParityTest(cameraPos, lookAt, fov);

        System.out.println("\n=== Basic GPU/CPU Parity Test ===");
        System.out.printf("Camera: (%.1f, %.1f, %.1f) looking at (%.1f, %.1f, %.1f)%n",
                cameraPos.x, cameraPos.y, cameraPos.z, lookAt.x, lookAt.y, lookAt.z);
        result.printReport();

        assertTrue(result.accuracy >= ACCURACY_THRESHOLD,
                String.format("Accuracy %.2f%% below threshold %.2f%%",
                        result.accuracy * 100, ACCURACY_THRESHOLD * 100));
    }

    @Test
    @DisplayName("GPU/CPU parity - multiple camera angles")
    void testMultipleAngles() {
        Assumptions.assumeTrue(openclAvailable, "OpenCL not available");

        var lookAt = new Vector3f(0.5f, 0.5f, 0.5f);
        float fov = 60.0f;

        // Test from 4 different camera positions
        Vector3f[] cameraPositions = {
                new Vector3f(2.0f, 2.0f, 2.0f),   // Corner view (primary)
                new Vector3f(2.0f, 0.5f, 0.5f),   // Side view (+X)
                new Vector3f(0.5f, 2.0f, 0.5f),   // Top view (+Y)
                new Vector3f(0.5f, 0.5f, 2.0f),   // Front view (+Z)
        };

        System.out.println("\n=== Multi-Angle GPU/CPU Parity Test ===");

        double totalAccuracy = 0;
        int totalMatches = 0;
        int totalRays = 0;
        double minAccuracy = 1.0;

        for (int i = 0; i < cameraPositions.length; i++) {
            var cameraPos = cameraPositions[i];
            var result = runParityTest(cameraPos, lookAt, fov);

            System.out.printf("\nCamera %d: (%.1f, %.1f, %.1f)%n",
                    i + 1, cameraPos.x, cameraPos.y, cameraPos.z);
            System.out.printf("  Matches: %d/%d (%.2f%%)%n",
                    result.matches, result.totalRays, result.accuracy * 100);

            totalAccuracy += result.accuracy;
            totalMatches += result.matches;
            totalRays += result.totalRays;
            minAccuracy = Math.min(minAccuracy, result.accuracy);
        }

        double avgAccuracy = totalAccuracy / cameraPositions.length;
        System.out.printf("\nOverall: %d/%d rays matched (%.2f%% average, %.2f%% minimum)%n",
                totalMatches, totalRays, avgAccuracy * 100, minAccuracy * 100);

        // The historical 60% threshold dated from the broken-harness era (the kernel
        // flagged the tree-independent root-cube silhouette as hits, Luciferase-6fui1
        // defect A; worst angle measured 26.15%). With real parity the hardware
        // baseline is 99.68% minimum (Apple M4 Max, 2026-06-11); 95% matches the
        // basic-parity threshold, leaves headroom for cross-GPU FP jitter on
        // boundary-grazing rays, and still catches any silhouette-class regression.
        assertTrue(minAccuracy >= 0.95,
                String.format("Minimum accuracy %.2f%% below threshold 95%%", minAccuracy * 100));
    }

    /**
     * A structure built from voxels with contours still agrees between the OpenCL kernel and the CPU reader as well
     * as the same structure without contours does (Luciferase-r8jrw). This does not test the contour frame: on this
     * scene the contours change few hits (the printed count), so agreement is not evidence about them; the
     * hand-built leaf tests below are. Not run in CI (no GPU).
     */
    @Test
    @DisplayName("GPU/CPU parity - voxel-built structure with contours agrees as well as without")
    void testVoxelBuiltContoursKeepAgreement() {
        Assumptions.assumeTrue(openclAvailable, "OpenCL not available");

        var voxels = ContourFixtures.sphere(32, 32, 32, 14f);
        var contoured = new ESVTBuilder().buildFromVoxels(voxels, 5, 64);
        assertTrue(contoured.hasContours(), "the scene must carry contours or this test checks nothing");
        var plain = new ESVTBuilder(ESVTBuilder.NO_CONTOURS).buildFromVoxels(voxels, 5, 64);

        var cameraPos = new Vector3f(2.0f, 2.0f, 2.0f);
        var lookAt = new Vector3f(0.5f, 0.5f, 0.5f);
        float fov = 60.0f;
        var rays = generateRays(cameraPos, lookAt, fov, FRAME_SIZE, FRAME_SIZE);
        var cpu = new ESVTTraversal();
        int bothHit = 0, differing = 0;
        for (var ray : rays) {
            var withContours = cpu.castRay(ray, contoured.nodes(), contoured.contours(), contoured.farPointers(), 0);
            var without = cpu.castRay(ray, plain.nodes(), null, plain.farPointers(), 0);
            if (withContours.hit && without.hit) {
                bothHit++;
                if (Math.abs(withContours.t - without.t) > TOLERANCE) {
                    differing++;
                }
            }
        }
        System.out.printf("Contours change %d of %d rays that hit with and without them (%d rays in the frame)%n",
                          differing, bothHit, rays.size());

        var withResult = runParityTest(contoured, cameraPos, lookAt, fov);
        var withoutResult = runParityTest(plain, cameraPos, lookAt, fov);
        System.out.printf("Agreement with contours %.2f%%, without %.2f%%%n", withResult.accuracy * 100,
                          withoutResult.accuracy * 100);
        assertTrue(withResult.accuracy >= ACCURACY_THRESHOLD,
                String.format("Accuracy %.2f%% below threshold %.2f%%", withResult.accuracy * 100,
                              ACCURACY_THRESHOLD * 100));
        assertTrue(withResult.accuracy >= withoutResult.accuracy - 0.005,
                String.format("Contours cost agreement: %.2f%% with, %.2f%% without", withResult.accuracy * 100,
                              withoutResult.accuracy * 100));
    }

    /**
     * The voxel-built sphere and block, plain and contoured, from eight cameras: the OpenCL kernel against the CPU
     * reader, compared by the rays that hit and not by the rays in the frame (Luciferase-r8jrw). A frame is mostly
     * background that both readers miss, so an accuracy over all rays stays high even when the kernel hits little;
     * the figure that matters is how many of the CPU's hits the kernel reproduces at the same point. Each camera
     * must see a floor of CPU hits (300; 100 for the three far views in the plane x = z), and the kernel must
     * reproduce 98% of them and report no more than 2% extra. The cameras include views from below and from the -x
     * side, onto parts of the cube outside the old type-0 root, views whose centre rays lie in the plane x = z, and
     * one from inside the solid. Not run in CI (no GPU).
     */
    @Test
    @DisplayName("GPU/CPU parity - voxel-built sphere and block, plain and contoured, by hits")
    void testVoxelBuiltSphereAndBlockParityByHits() {
        Assumptions.assumeTrue(openclAvailable, "OpenCL not available");

        var lookAt = new Vector3f(0.5f, 0.5f, 0.5f);
        float fov = 40.0f;
        // The first four sit on no symmetry plane of the cube (x = y, y = z, x = z). The next three put the centre
        // columns of rays exactly in the plane x = z that two root tetrahedra share: before the barycentric bounds
        // got a shared tolerance (MollerTrumboreIntersection.BOUNDARY_TOLERANCE) the kernel missed 0 to 13 of the
        // 116 to 236 CPU hits in a view, and in some views hit a different tetrahedron than the CPU reader did. They are far
        // away, so they have few hits (the floor is lower). The last is inside the sphere: every ray starts inside a
        // leaf tetrahedron, and all three readers take that as a hit at t = 0.
        Vector3f[] cameras = { new Vector3f(1.25f, 1.15f, 1.05f), new Vector3f(-0.8f, 0.45f, 0.9f),
                               new Vector3f(0.55f, -0.8f, 0.35f), new Vector3f(0.3f, 0.7f, -0.9f),
                               new Vector3f(2.0f, 2.0f, 2.0f), new Vector3f(2.0f, 1.3f, 2.0f),
                               new Vector3f(1.7f, 2.2f, 1.7f), new Vector3f(0.47f, 0.52f, 0.40f) };
        int[] minHits = { 300, 300, 300, 300, 100, 100, 100, 300 };
        var scenes = new java.util.LinkedHashMap<String, java.util.List<com.hellblazer.luciferase.geometry.Point3i>>();
        scenes.put("sphere", ContourFixtures.sphere(32, 32, 32, 14f));
        scenes.put("block", ContourFixtures.block(16, 48, 16, 48, 12, 30));

        var failures = new ArrayList<String>();
        for (var scene : scenes.entrySet()) {
            for (boolean contoured : new boolean[] { false, true }) {
                var builder = contoured ? new ESVTBuilder() : new ESVTBuilder(ESVTBuilder.NO_CONTOURS);
                var data = builder.buildFromVoxels(scene.getValue(), 5, 64);
                assertEquals(0, builder.leavesDrawnElsewhere());
                assertEquals(contoured, data.hasContours(), "contours present exactly when asked for");
                for (int cam = 0; cam < cameras.length; cam++) {
                    var r = runParityTest(data, cameras[cam], lookAt, fov);
                    double reproduced = r.cpuHits == 0 ? 0 : (double) r.agreedHits / r.cpuHits;
                    int extra = r.gpuHits - r.agreedHits;
                    System.out.printf("PARITY %s %s camera %d: CPU hits %d, kernel hits %d, agreed %d (%.2f%% of CPU hits), "
                                      + "kernel-only %d; all-ray agreement %.2f%%%n", scene.getKey(),
                                      contoured ? "contoured" : "plain", cam, r.cpuHits, r.gpuHits, r.agreedHits,
                                      reproduced * 100, extra, r.accuracy * 100);
                    for (int m = 0; m < Math.min(6, r.mismatchDetails.size()); m++) {
                        System.out.println("   " + r.mismatchDetails.get(m));
                    }
                    var label = scene.getKey() + (contoured ? " contoured" : " plain") + " camera " + cam;
                    if (r.cpuHits < minHits[cam]) {
                        failures.add(label + ": only " + r.cpuHits + " CPU hits, the view shows too little");
                    }
                    if (cam == cameras.length - 1 && r.cpuHits < 0.98 * r.totalRays) {
                        failures.add(label + ": inside the sphere only " + r.cpuHits + " of " + r.totalRays
                                     + " CPU rays hit");
                    }
                    if (reproduced < 0.98) {
                        failures.add(label + ": kernel reproduces " + r.agreedHits + " of " + r.cpuHits + " CPU hits");
                    }
                    if (extra > Math.max(1, r.cpuHits / 50)) {
                        failures.add(label + ": " + extra + " hits only the kernel reports");
                    }
                }
            }
        }
        assertTrue(failures.isEmpty(), String.join("; ", failures));
    }

    /**
     * A tree that went through the memory optimizer, the coalescing optimizer and the whole pipeline, against the CPU
     * reader and against the same tree before the optimizers (Luciferase-r8jrw). The optimizers reorder nodes and
     * rewrite every child pointer; the kernel reads those pointers on the device, including the far pointer table of
     * the large block, whose far table the coalescing order grows from 16 entries to thousands. For each optimized
     * tree the CPU reader must cast the rays it cast before (same hit count), and the kernel must reproduce 98% of
     * the CPU's hits and report no more than 2% extra. Not run in CI (no GPU).
     */
    @Test
    @DisplayName("GPU/CPU parity - optimized trees, by hits")
    void testOptimizedTreesParityByHits() {
        Assumptions.assumeTrue(openclAvailable, "OpenCL not available");

        var lookAt = new Vector3f(0.5f, 0.5f, 0.5f);
        float fov = 40.0f;
        Vector3f[] cameras = { new Vector3f(1.25f, 1.15f, 1.05f), new Vector3f(-0.8f, 0.45f, 0.9f),
                               new Vector3f(0.55f, -0.8f, 0.35f), new Vector3f(0.3f, 0.7f, -0.9f) };
        var scenes = new java.util.LinkedHashMap<String, ESVTData>();
        scenes.put("sphere", new ESVTBuilder().buildFromVoxels(ContourFixtures.sphere(32, 32, 32, 14f), 5, 64));
        scenes.put("block", new ESVTBuilder().buildFromVoxels(ContourFixtures.block(16, 48, 16, 48, 12, 30), 5, 64));
        scenes.put("large", new ESVTBuilder(ESVTBuilder.NO_CONTOURS).buildFromVoxels(
            ContourFixtures.sphere(32, 32, 32, 20f), 6, 64));
        var memory = new com.hellblazer.luciferase.esvt.optimization.ESVTMemoryOptimizer();
        var coalescing = new com.hellblazer.luciferase.esvt.optimization.ESVTCoalescingOptimizer();
        var pipeline = com.hellblazer.luciferase.esvt.optimization.ESVTOptimizationPipeline.createDefaultPipeline();

        var failures = new ArrayList<String>();
        for (var scene : scenes.entrySet()) {
            var original = scene.getValue();
            var variants = new java.util.LinkedHashMap<String, ESVTData>();
            variants.put("memory", memory.optimizeMemoryLayout(original));
            variants.put("coalescing", coalescing.optimizeForCoalescing(original));
            variants.put("pipeline", pipeline.optimize(original).optimizedData());
            for (int cam = 0; cam < cameras.length; cam++) {
                var before = runParityTest(original, cameras[cam], lookAt, fov);
                for (var variant : variants.entrySet()) {
                    var r = runParityTest(variant.getValue(), cameras[cam], lookAt, fov);
                    double reproduced = r.cpuHits == 0 ? 0 : (double) r.agreedHits / r.cpuHits;
                    int extra = r.gpuHits - r.agreedHits;
                    System.out.printf("PARITY optimized %s %s camera %d (%d far pointers): CPU hits %d (before %d), "
                                      + "kernel hits %d (before %d), agreed %d (%.2f%% of CPU hits), kernel-only %d%n",
                                      scene.getKey(), variant.getKey(), cam, variant.getValue().farPointerCount(),
                                      r.cpuHits, before.cpuHits, r.gpuHits, before.gpuHits, r.agreedHits,
                                      reproduced * 100, extra);
                    var label = scene.getKey() + " " + variant.getKey() + " camera " + cam;
                    if (r.cpuHits != before.cpuHits) {
                        failures.add(label + ": CPU hits " + r.cpuHits + " after the optimizer, " + before.cpuHits + " before");
                    }
                    if (r.cpuHits < 300) {
                        failures.add(label + ": only " + r.cpuHits + " CPU hits, the view shows too little");
                    }
                    if (reproduced < 0.98) {
                        failures.add(label + ": kernel reproduces " + r.agreedHits + " of " + r.cpuHits + " CPU hits");
                    }
                    if (extra > Math.max(1, r.cpuHits / 50)) {
                        failures.add(label + ": " + extra + " hits only the kernel reports");
                    }
                }
            }
        }
        assertTrue(failures.isEmpty(), String.join("; ", failures));
    }

    /**
     * A file the {@code build} command wrote from a mesh (a UV sphere, OBJ, grid 64, contours on), read back, against
     * the CPU reader: the same hit criteria as the voxel-built scenes (Luciferase-r8jrw). The file passed the strict
     * validator and the tree check before the kernel saw it, and the kernel must reproduce 98% of the CPU's hits with
     * no more than 2% extra, from four cameras that see at least 300 CPU hits each. Not run in CI (no GPU).
     */
    @Test
    @DisplayName("GPU/CPU parity - a file written by the build command, by hits")
    void testBuiltFileParityByHits(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        Assumptions.assumeTrue(openclAvailable, "OpenCL not available");

        var obj = com.hellblazer.luciferase.render.model.ModelFixtures.writeObj(
            dir.resolve("sphere.obj"), com.hellblazer.luciferase.render.model.ModelFixtures.sphere());
        var config = new com.hellblazer.luciferase.esvt.app.ESVTCommandLine.Config();
        config.inputFile = obj.toString();
        config.outputFile = dir.resolve("sphere.esvt").toString();
        config.gridResolution = 64;
        config.quiet = true;
        var sink = new java.io.PrintStream(new java.io.ByteArrayOutputStream());
        assertEquals(0, new com.hellblazer.luciferase.esvt.app.ESVTBuildMode(config, sink).execute());
        ESVTData data;
        try (var in = new com.hellblazer.luciferase.esvt.io.ESVTDeserializer()) {
            data = in.deserialize(dir.resolve("sphere.esvt"));
        }
        assertTrue(new com.hellblazer.luciferase.esvt.validation.ESVTStructureValidator(
            com.hellblazer.luciferase.esvt.validation.ESVTStructureValidator.Config.strictConfig()).validate(data).valid());

        var lookAt = new Vector3f(0.5f, 0.5f, 0.5f);
        Vector3f[] cameras = { new Vector3f(1.25f, 1.15f, 1.05f), new Vector3f(-0.8f, 0.45f, 0.9f),
                               new Vector3f(0.55f, -0.8f, 0.35f), new Vector3f(0.3f, 0.7f, -0.9f) };
        var failures = new ArrayList<String>();
        for (int cam = 0; cam < cameras.length; cam++) {
            var r = runParityTest(data, cameras[cam], lookAt, 40.0f);
            double reproduced = r.cpuHits == 0 ? 0 : (double) r.agreedHits / r.cpuHits;
            int extra = r.gpuHits - r.agreedHits;
            System.out.printf("PARITY built file (%d nodes, %d leaves) camera %d: CPU hits %d, kernel hits %d, agreed %d "
                              + "(%.2f%% of CPU hits), kernel-only %d%n", data.nodeCount(), data.leafCount(), cam,
                              r.cpuHits, r.gpuHits, r.agreedHits, reproduced * 100, extra);
            if (r.cpuHits < 300) {
                failures.add("camera " + cam + ": only " + r.cpuHits + " CPU hits, the view shows too little");
            }
            if (reproduced < 0.98) {
                failures.add("camera " + cam + ": kernel reproduces " + r.agreedHits + " of " + r.cpuHits + " CPU hits");
            }
            if (extra > Math.max(1, r.cpuHits / 50)) {
                failures.add("camera " + cam + ": " + extra + " hits only the kernel reports");
            }
        }
        assertTrue(failures.isEmpty(), String.join("; ", failures));
    }

    /**
     * A tree built from a mesh and its triangles (thin contour slabs, and the empty slab on every leaf no triangle
     * crosses) against the CPU reader, which clips the ray to the slab (owner decision 2026-12-22). The kernel must
     * clip the same way: it reproduces 98% of the CPU's hits and reports no more than 2% extra, from four cameras that
     * see at least 300 CPU hits each, and the clip must be in play in each view: the CPU reader with the clip off
     * hits at least 3% more rays than with it on, so a kernel that did not clip would fail the extra-hits test.
     * Not run in CI (no GPU).
     */
    @Test
    @DisplayName("GPU/CPU parity - a mesh-built tree whose slabs clip the ray, by hits")
    void testClippedMeshTreeParityByHits() throws Exception {
        Assumptions.assumeTrue(openclAvailable, "OpenCL not available");

        var scene = com.hellblazer.luciferase.esvt.builder.ContourScenes.sphereMesh(40);
        var data = new ESVTBuilder().buildFromVoxels(scene.voxels(), 6, scene.grid(), null, scene.triangles());
        assertTrue(data.hasContours());
        var lookAt = new Vector3f(0.5f, 0.5f, 0.5f);
        Vector3f[] cameras = { new Vector3f(1.25f, 1.15f, 1.05f), new Vector3f(-0.8f, 0.45f, 0.9f),
                               new Vector3f(0.55f, -0.8f, 0.35f), new Vector3f(0.3f, 0.7f, -0.9f) };
        var failures = new ArrayList<String>();
        for (int cam = 0; cam < cameras.length; cam++) {
            var r = runParityTest(data, cameras[cam], lookAt, 40.0f);
            var unclipped = new ESVTTraversal();
            unclipped.setSlabClip(false);
            int noClipHits = 0;
            for (var ray : generateRays(cameras[cam], lookAt, 40.0f, FRAME_SIZE, FRAME_SIZE)) {
                if (unclipped.castRay(ray, data.nodes(), data.contours(), data.farPointers(), 0).hit) {
                    noClipHits++;
                }
            }
            double reproduced = r.cpuHits == 0 ? 0 : (double) r.agreedHits / r.cpuHits;
            int extra = r.gpuHits - r.agreedHits;
            System.out.printf("PARITY clipped mesh tree (%d nodes) camera %d: CPU hits %d (%d without the clip), "
                              + "kernel hits %d, agreed %d (%.2f%% of CPU hits), kernel-only %d%n", data.nodeCount(), cam,
                              r.cpuHits, noClipHits, r.gpuHits, r.agreedHits, reproduced * 100, extra);
            if (r.cpuHits < 300) {
                failures.add("camera " + cam + ": only " + r.cpuHits + " CPU hits, the view shows too little");
            }
            if (noClipHits < 1.03 * r.cpuHits) {
                failures.add("camera " + cam + ": the clip removes only " + (noClipHits - r.cpuHits) + " of " + noClipHits
                             + " hits, too few to show a kernel clipping");
            }
            if (reproduced < 0.98) {
                failures.add("camera " + cam + ": kernel reproduces " + r.agreedHits + " of " + r.cpuHits + " CPU hits");
            }
            if (extra > Math.max(1, r.cpuHits / 50)) {
                failures.add("camera " + cam + ": " + extra + " hits only the kernel reports");
            }
        }
        assertTrue(failures.isEmpty(), String.join("; ", failures));
    }

    /**
     * A camera far from the cube (Luciferase-r8jrw): the kernel moves a ray to start 0.25 before the cube, as the CPU
     * reader does, so its float error does not grow with the camera distance. The mesh tree is seen from 100 and 300
     * away along three directions, with a field of view that fills the frame with the cube; the kernel must reproduce
     * 99.9% of the CPU's hits, report at most one extra (without the move it reproduces 99.3% to 100% and reports up
     * to 7 extra, from the camera at 100 and 300: the 98% of the other tests would pass it), and match the CPU's position and distance within the
     * tolerance of {@code compareResults}. The cameras stop at 300: the renderer's rays come from a point 0.1 in front
     * of the camera, and at 1000 the float rounding of that point (6e-5) is the size of its lateral offset (7e-5), so
     * the rays are quantised and a view may meet the cube with 18 rays (both readers agree, but the view shows nothing);
     * the CPU readers' far camera at 1000 is covered by {@code ESVTContourClipTest.aFarCameraLosesNoHit}.
     * Not run in CI (no GPU).
     */
    @Test
    @DisplayName("GPU/CPU parity - a mesh-built tree seen from a far camera, by hits")
    void testFarCameraMeshTreeParityByHits() throws Exception {
        Assumptions.assumeTrue(openclAvailable, "OpenCL not available");

        var scene = com.hellblazer.luciferase.esvt.builder.ContourScenes.sphereMesh(40);
        var data = new ESVTBuilder().buildFromVoxels(scene.voxels(), 6, scene.grid(), null, scene.triangles());
        assertTrue(data.hasContours());
        var lookAt = new Vector3f(0.5f, 0.5f, 0.5f);
        Vector3f[] directions = { new Vector3f(1.25f, 1.15f, 1.05f), new Vector3f(-0.8f, 0.45f, 0.9f),
                                  new Vector3f(0.3f, 0.7f, -0.9f) };
        var failures = new ArrayList<String>();
        for (float distance : new float[] { 100f, 300f }) {
            for (int cam = 0; cam < directions.length; cam++) {
                var dir = new Vector3f(directions[cam]);
                dir.normalize();
                dir.scale(distance);
                var camera = new Vector3f(lookAt);
                camera.add(dir);
                float fov = (float) Math.toDegrees(2 * Math.atan(0.7 / distance));
                var r = runParityTest(data, camera, lookAt, fov);
                double reproduced = r.cpuHits == 0 ? 0 : (double) r.agreedHits / r.cpuHits;
                int extra = r.gpuHits - r.agreedHits;
                System.out.printf("PARITY far camera %.0f direction %d: CPU hits %d, kernel hits %d, agreed %d (%.2f%% of CPU hits), "
                                  + "kernel-only %d, distance mismatches %d%n", distance, cam, r.cpuHits, r.gpuHits, r.agreedHits,
                                  reproduced * 100, extra, r.distanceMismatches);
                if (r.cpuHits < 300) {
                    failures.add("camera " + distance + "/" + cam + ": only " + r.cpuHits + " CPU hits");
                }
                if (reproduced < 0.999) {
                    failures.add("camera " + distance + "/" + cam + ": kernel reproduces " + r.agreedHits + " of " + r.cpuHits);
                }
                if (extra > 1) {
                    failures.add("camera " + distance + "/" + cam + ": " + extra + " hits only the kernel reports");
                }
            }
        }
        assertTrue(failures.isEmpty(), String.join("; ", failures));
    }

    /**
     * A tree without clip stamps, the contours of a builder before the slab held the surface, is not clipped by the
     * kernel (Luciferase-r8jrw): it refines the hit as the readers did before the clip, which the CPU reader does for
     * an unstamped tree and {@code setSlabClip(false)} does for any tree. The kernel must hit what the CPU hits, and
     * the CPU's hits must equal its no-clip hits. A kernel that clipped every contour hits at least 3% fewer rays.
     * Not run in CI (no GPU).
     */
    @Test
    @DisplayName("GPU/CPU parity - an unstamped mesh tree is not clipped")
    void testUnstampedMeshTreeParityByHits() throws Exception {
        Assumptions.assumeTrue(openclAvailable, "OpenCL not available");

        var scene = com.hellblazer.luciferase.esvt.builder.ContourScenes.sphereMesh(40);
        var stamped = new ESVTBuilder().buildFromVoxels(scene.voxels(), 6, scene.grid(), null, scene.triangles());
        var data = ContourFixtures.withoutClipStamp(stamped);
        var lookAt = new Vector3f(0.5f, 0.5f, 0.5f);
        Vector3f[] cameras = { new Vector3f(1.25f, 1.15f, 1.05f), new Vector3f(-0.8f, 0.45f, 0.9f),
                               new Vector3f(0.55f, -0.8f, 0.35f), new Vector3f(0.3f, 0.7f, -0.9f) };
        var failures = new ArrayList<String>();
        for (int cam = 0; cam < cameras.length; cam++) {
            var r = runParityTest(data, cameras[cam], lookAt, 40.0f);
            int clippedHits = 0;
            var clip = new ESVTTraversal();
            for (var ray : generateRays(cameras[cam], lookAt, 40.0f, FRAME_SIZE, FRAME_SIZE)) {
                if (clip.castRay(ray, stamped.nodes(), stamped.contours(), stamped.farPointers(), 0).hit) {
                    clippedHits++;
                }
            }
            double reproduced = r.cpuHits == 0 ? 0 : (double) r.agreedHits / r.cpuHits;
            int extra = r.gpuHits - r.agreedHits;
            System.out.printf("PARITY unstamped mesh tree camera %d: CPU hits %d (%d if stamped), kernel hits %d, agreed %d "
                              + "(%.2f%% of CPU hits), kernel-only %d%n", cam, r.cpuHits, clippedHits, r.gpuHits,
                              r.agreedHits, reproduced * 100, extra);
            if (r.cpuHits < 300) {
                failures.add("camera " + cam + ": only " + r.cpuHits + " CPU hits");
            }
            if (r.cpuHits < 1.03 * clippedHits) {
                failures.add("camera " + cam + ": the unstamped tree hits " + r.cpuHits + " against " + clippedHits
                             + " stamped, too few more to show the kernel not clipping");
            }
            if (reproduced < 0.98) {
                failures.add("camera " + cam + ": kernel reproduces " + r.agreedHits + " of " + r.cpuHits + " CPU hits");
            }
            if (extra > Math.max(1, r.cpuHits / 50)) {
                failures.add("camera " + cam + ": " + extra + " hits only the kernel reports");
            }
        }
        assertTrue(failures.isEmpty(), String.join("; ", failures));
    }

    /**
     * A contour index past the end of the contour buffer is no contour (Luciferase-r8jrw): the leaf is hit at its entry,
     * as the CPU reader does, and the kernel reads nothing past the buffer. The tree keeps its stamped nodes and loses
     * the second half of its contour table, so about half its leaves point past the end; a kernel that read past the
     * buffer would clip those leaves with whatever lies there. Not run in CI (no GPU; gated by RUN_GPU_TESTS). It has no
     * failing-first evidence: with the kernel's bounds check removed it still passed on Apple OpenCL, so it does not show
     * the check works; it shows the CPU reader and the kernel agree on a truncated table.
     */
    @Test
    @DisplayName("GPU/CPU parity - a contour index past the buffer is no contour")
    void testContourIndexPastTheBufferIsNoContour() throws Exception {
        Assumptions.assumeTrue(openclAvailable, "OpenCL not available");

        var scene = com.hellblazer.luciferase.esvt.builder.ContourScenes.sphereMesh(40);
        var full = new ESVTBuilder().buildFromVoxels(scene.voxels(), 6, scene.grid(), null, scene.triangles());
        var kept = java.util.Arrays.copyOf(full.contours(), full.contours().length / 2);
        var data = new ESVTData(full.nodes(), kept, full.farPointers(), full.rootType(), full.maxDepth(),
                                full.leafCount(), full.internalCount(), full.gridResolution(), full.leafVoxelCoords());
        var lookAt = new Vector3f(0.5f, 0.5f, 0.5f);
        Vector3f[] cameras = { new Vector3f(1.25f, 1.15f, 1.05f), new Vector3f(-0.8f, 0.45f, 0.9f),
                               new Vector3f(0.55f, -0.8f, 0.35f), new Vector3f(0.3f, 0.7f, -0.9f) };
        var failures = new ArrayList<String>();
        for (int cam = 0; cam < cameras.length; cam++) {
            var r = runParityTest(data, cameras[cam], lookAt, 40.0f);
            double reproduced = r.cpuHits == 0 ? 0 : (double) r.agreedHits / r.cpuHits;
            int extra = r.gpuHits - r.agreedHits;
            System.out.printf("PARITY truncated contour table camera %d: CPU hits %d, kernel hits %d, agreed %d (%.2f%% of "
                              + "CPU hits), kernel-only %d%n", cam, r.cpuHits, r.gpuHits, r.agreedHits, reproduced * 100,
                              extra);
            if (r.cpuHits < 300) {
                failures.add("camera " + cam + ": only " + r.cpuHits + " CPU hits");
            }
            if (reproduced < 0.98) {
                failures.add("camera " + cam + ": kernel reproduces " + r.agreedHits + " of " + r.cpuHits + " CPU hits");
            }
            if (extra > Math.max(1, r.cpuHits / 50)) {
                failures.add("camera " + cam + ": " + extra + " hits only the kernel reports");
            }
        }
        assertTrue(failures.isEmpty(), String.join("; ", failures));
    }

    /**
     * Every Morton child of a type-0 root as a one-leaf structure (Luciferase-r8jrw), plain and with an oblique
     * contour plane (normal (1,2,3)) through the leaf's centroid, from a camera on each side of the plane. The
     * leaf's geometry is exact, so the contour moves many rays, and the eight leaves have anchors that differ on
     * every axis: a kernel that measures from the world origin, or leaves out one axis of the anchor, puts the plane
     * elsewhere and disagrees with the CPU reader. A leaf agrees when at most 2% of the rays the CPU hits differ.
     * Not run in CI (no GPU).
     */
    @Test
    @DisplayName("GPU/CPU parity - hand-built leaf at all eight Morton indices, plain and contoured")
    void testHandBuiltLeafParityAtAllMortonIndices() {
        Assumptions.assumeTrue(openclAvailable, "OpenCL not available");

        float fov = 40.0f;
        var cpu = new ESVTTraversal();
        var failures = new ArrayList<String>();
        for (int morton = 0; morton < 8; morton++) {
            var leaf = ContourFixtures.planeThroughCentroid(morton, new Vector3f(1, 2, 3));
            var c = ContourFixtures.centroid(leaf.verts());
            var lookAt = new Vector3f(c[0], c[1], c[2]);
            var n = leaf.unitNormal();
            // One camera on the normal's side, one on the other side, each a little off the normal's line
            var cameras = new Vector3f[] { new Vector3f(c[0] + 1.2f * n.x + 0.1f, c[1] + 1.2f * n.y, c[2] + 1.2f * n.z - 0.1f),
                                           new Vector3f(c[0] - 1.2f * n.x - 0.1f, c[1] - 1.2f * n.y, c[2] - 1.2f * n.z + 0.1f) };
            for (int cam = 0; cam < cameras.length; cam++) {
                var rays = generateRays(cameras[cam], lookAt, fov, FRAME_SIZE, FRAME_SIZE);
                int hits = 0, moved = 0;
                for (var ray : rays) {
                    var with = cpu.castRay(ray, leaf.contoured().nodes(), leaf.contoured().contours(), null, 0);
                    var without = cpu.castRay(ray, leaf.plain().nodes(), null, null, 0);
                    if (with.hit) {
                        hits++;
                    }
                    if (with.hit && without.hit && Math.abs(with.t - without.t) > 1e-3f) {
                        moved++;
                    }
                }
                var plainResult = runParityTest(leaf.plain(), cameras[cam], lookAt, fov);
                var contouredResult = runParityTest(leaf.contoured(), cameras[cam], lookAt, fov);
                int plainBad = plainResult.hitMismatches + plainResult.positionMismatches + plainResult.distanceMismatches;
                int contouredBad = contouredResult.hitMismatches + contouredResult.positionMismatches
                                   + contouredResult.distanceMismatches;
                System.out.printf("PARITY Morton %d camera %d: %d CPU hits, contour moves %d; mismatched rays plain %d, "
                                  + "contoured %d (hit/miss %d, position %d, distance %d)%n", morton, cam, hits, moved,
                                  plainBad, contouredBad, contouredResult.hitMismatches,
                                  contouredResult.positionMismatches, contouredResult.distanceMismatches);
                int allowed = Math.max(1, hits / 50);
                if (moved < 30) {
                    failures.add("Morton " + morton + " camera " + cam + ": contour moves only " + moved + " rays");
                }
                if (plainBad > allowed) {
                    failures.add("Morton " + morton + " camera " + cam + ": plain leaf mismatches " + plainBad + " of " + hits);
                }
                if (contouredBad > allowed) {
                    failures.add("Morton " + morton + " camera " + cam + ": contoured leaf mismatches " + contouredBad + " of " + hits);
                }
            }
        }
        assertTrue(failures.isEmpty(), String.join("; ", failures));
    }

    @Test
    @DisplayName("GPU/CPU parity - detailed mismatch analysis")
    void testDetailedAnalysis() {
        Assumptions.assumeTrue(openclAvailable, "OpenCL not available");

        var cameraPos = new Vector3f(2.0f, 2.0f, 2.0f);
        var lookAt = new Vector3f(0.5f, 0.5f, 0.5f);
        float fov = 60.0f;

        var result = runParityTest(cameraPos, lookAt, fov);

        System.out.println("\n=== Detailed Mismatch Analysis ===");
        System.out.printf("Total rays: %d%n", result.totalRays);
        System.out.printf("Matching rays: %d (%.2f%%)%n", result.matches, result.accuracy * 100);
        System.out.printf("Hit mismatches: %d%n", result.hitMismatches);
        System.out.printf("Position mismatches: %d%n", result.positionMismatches);
        System.out.printf("Distance mismatches: %d%n", result.distanceMismatches);

        if (!result.mismatchDetails.isEmpty()) {
            System.out.println("\nFirst 20 mismatches:");
            for (int i = 0; i < Math.min(20, result.mismatchDetails.size()); i++) {
                System.out.println("  " + result.mismatchDetails.get(i));
            }
        }

        // Every ray is in exactly one class, and each mismatch has its detail line
        assertEquals(FRAME_SIZE * FRAME_SIZE, result.totalRays);
        assertEquals(result.totalRays, result.matches + result.hitMismatches + result.positionMismatches
                                       + result.distanceMismatches);
        assertEquals(result.totalRays - result.matches, result.mismatchDetails.size());
        // Most rays of this sparse sphere miss, so agreement over all rays says little: hold the hits as well
        assertTrue(result.cpuHits > 0, "the view shows nothing of the sphere");
        // Devices differ on grazing rays: the tolerance of the multi-view parity test above
        assertTrue(result.agreedHits >= 0.98 * result.cpuHits,
                   "kernel reproduces " + result.agreedHits + " of " + result.cpuHits + " CPU hits");
        assertTrue(result.gpuHits - result.agreedHits <= Math.max(1, result.cpuHits / 50),
                   (result.gpuHits - result.agreedHits) + " hits only the kernel reports");
        assertTrue(result.accuracy >= ACCURACY_THRESHOLD, "accuracy " + result.accuracy);
    }

    /**
     * Run a parity test comparing GPU and CPU traversal results.
     */
    private ParityResult runParityTest(Vector3f cameraPos, Vector3f lookAt, float fov) {
        return runParityTest(testData, cameraPos, lookAt, fov);
    }

    private ParityResult runParityTest(ESVTData testData, Vector3f cameraPos, Vector3f lookAt, float fov) {
        var result = new ParityResult();

        try (var renderer = new ESVTOpenCLRenderer(FRAME_SIZE, FRAME_SIZE)) {
            renderer.initialize();
            renderer.uploadData(testData);

            // Render frame on GPU
            renderer.renderFrame(cameraPos, lookAt, fov);

            // Get GPU results via test accessors
            var resultBuffer = renderer.getResultBufferForTesting();
            var normalBuffer = renderer.getNormalBufferForTesting();

            // Generate rays on CPU matching GPU logic
            var rays = generateRays(cameraPos, lookAt, fov, FRAME_SIZE, FRAME_SIZE);

            // Create CPU traversal instance
            var cpuTraversal = new ESVTTraversal();
            var nodes = testData.nodes();
            var contours = testData.hasContours() ? testData.contours() : null;
            var farPointers = testData.hasFarPointers() ? testData.farPointers() : null;

            result.totalRays = rays.size();

            // Compare each ray
            for (int i = 0; i < rays.size(); i++) {
                var ray = rays.get(i);

                // GPU result: xyz, distance in resultBuffer; nx, ny, nz, hit_flag in normalBuffer
                float gpuX = resultBuffer.get(i * 4);
                float gpuY = resultBuffer.get(i * 4 + 1);
                float gpuZ = resultBuffer.get(i * 4 + 2);
                float gpuDist = resultBuffer.get(i * 4 + 3);

                float normalX = normalBuffer.get(i * 4);
                float normalY = normalBuffer.get(i * 4 + 1);
                float normalZ = normalBuffer.get(i * 4 + 2);
                float gpuHitFlag = normalBuffer.get(i * 4 + 3);
                boolean gpuHit = gpuHitFlag > 0.5f;

                // CPU traversal — always pass farPointers; the 5-arg overload tolerates null
                // contours, and the short overload would silently drop the far-pointer table
                // (throwing or going vacuous on any far node).
                var cpuResult = cpuTraversal.castRay(ray, nodes, contours, farPointers, 0);

                // Compare results
                boolean matches = compareResults(gpuHit, gpuX, gpuY, gpuZ, gpuDist,
                        cpuResult, result, i, ray);

                if (cpuResult.hit) {
                    result.cpuHits++;
                }
                if (gpuHit) {
                    result.gpuHits++;
                }
                if (matches) {
                    result.matches++;
                    if (cpuResult.hit) {
                        result.agreedHits++;
                    }
                }
            }

            result.accuracy = (double) result.matches / result.totalRays;
        }

        return result;
    }

    /**
     * Compare GPU and CPU results with tolerance.
     */
    private boolean compareResults(boolean gpuHit, float gpuX, float gpuY, float gpuZ, float gpuDist,
                                   ESVTResult cpu, ParityResult stats, int rayIndex, ESVTRay ray) {
        boolean cpuHit = cpu.hit;

        // Check hit/miss agreement
        if (gpuHit != cpuHit) {
            stats.hitMismatches++;
            stats.mismatchDetails.add(String.format(
                    "Ray %d: Hit mismatch - GPU=%b, CPU=%b (ray origin=(%.3f,%.3f,%.3f) dir=(%.3f,%.3f,%.3f))",
                    rayIndex, gpuHit, cpuHit,
                    ray.originX, ray.originY, ray.originZ,
                    ray.directionX, ray.directionY, ray.directionZ));
            return false;
        }

        // Both miss - that's a match
        if (!gpuHit && !cpuHit) {
            return true;
        }

        // Both hit - compare positions and distances
        float cpuX = cpu.x;
        float cpuY = cpu.y;
        float cpuZ = cpu.z;
        float cpuDist = cpu.t;

        // Position comparison
        float posError = (float) Math.sqrt(
                (gpuX - cpuX) * (gpuX - cpuX) +
                        (gpuY - cpuY) * (gpuY - cpuY) +
                        (gpuZ - cpuZ) * (gpuZ - cpuZ));

        if (posError > TOLERANCE) {
            stats.positionMismatches++;
            stats.mismatchDetails.add(String.format(
                    "Ray %d: Position mismatch - GPU=(%.5f,%.5f,%.5f), CPU=(%.5f,%.5f,%.5f), error=%.6f",
                    rayIndex, gpuX, gpuY, gpuZ, cpuX, cpuY, cpuZ, posError));
            return false;
        }

        // Distance comparison
        float distError = Math.abs(gpuDist - cpuDist);
        if (distError > TOLERANCE) {
            stats.distanceMismatches++;
            stats.mismatchDetails.add(String.format(
                    "Ray %d: Distance mismatch - GPU=%.5f, CPU=%.5f, error=%.6f",
                    rayIndex, gpuDist, cpuDist, distError));
            return false;
        }

        return true;
    }

    /**
     * Generate rays matching GPU generateRays() logic.
     * Replicates AbstractOpenCLRenderer.generateRays() for CPU comparison.
     */
    private ArrayList<ESVTRay> generateRays(Vector3f cameraPos, Vector3f lookAt, float fov,
                                            int width, int height) {
        var rays = new ArrayList<ESVTRay>(width * height);

        // Create view matrix (lookAt)
        var viewMatrix = createViewMatrix(cameraPos, lookAt, new Vector3f(0, 1, 0));

        // Create projection matrix
        float aspect = (float) width / height;
        var projMatrix = createPerspectiveMatrix(fov, aspect, 0.1f, 100.0f);

        // Identity transforms for object/data space (same as GPU default)
        var identity = new Matrix4f();
        identity.setIdentity();

        // Compute inverse matrices for unprojection
        var invView = new Matrix4f();
        invView.invert(viewMatrix);

        var invProj = new Matrix4f();
        invProj.invert(projMatrix);

        // Camera position in world space
        var cameraPosWorld = new Vector3f(invView.m03, invView.m13, invView.m23);

        // For identity transforms, world space = data space
        var cameraPosDataSpace = new Vector3f(cameraPosWorld);

        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                // Normalized device coordinates [-1, 1]
                float ndcX = (2.0f * x / width) - 1.0f;
                float ndcY = 1.0f - (2.0f * y / height);

                // Unproject to view space
                var clipPos = new Vector4f(ndcX, ndcY, -1.0f, 1.0f);

                // Apply inverse projection
                var viewPos = new Vector4f();
                invProj.transform(clipPos, viewPos);
                viewPos.scale(1.0f / viewPos.w);

                // Apply inverse view to get world position
                var worldPos = new Vector4f();
                invView.transform(viewPos, worldPos);

                // Ray direction in data space (identity transform means world = data)
                var rayDir = new Vector3f(
                        worldPos.x - cameraPosDataSpace.x,
                        worldPos.y - cameraPosDataSpace.y,
                        worldPos.z - cameraPosDataSpace.z
                );
                rayDir.normalize();

                // Create ray with same tMin/tMax as GPU
                var ray = new ESVTRay(
                        cameraPosDataSpace.x, cameraPosDataSpace.y, cameraPosDataSpace.z,
                        rayDir.x, rayDir.y, rayDir.z
                );
                ray.tMin = 0.001f;
                ray.tMax = 1000.0f;

                rays.add(ray);
            }
        }

        return rays;
    }

    /**
     * Create a view (lookAt) matrix.
     * Handles the case where look direction is parallel to up vector.
     */
    private Matrix4f createViewMatrix(Vector3f eye, Vector3f center, Vector3f up) {
        var f = new Vector3f();
        f.sub(center, eye);
        f.normalize();

        // Handle case where look direction is parallel to up vector
        var actualUp = new Vector3f(up);
        var s = new Vector3f();
        s.cross(f, actualUp);
        if (s.lengthSquared() < 1e-6f) {
            // Look direction is parallel to up, use alternative up vector
            actualUp.set(0, 0, 1);
            s.cross(f, actualUp);
            if (s.lengthSquared() < 1e-6f) {
                actualUp.set(1, 0, 0);
                s.cross(f, actualUp);
            }
        }
        s.normalize();

        var u = new Vector3f();
        u.cross(s, f);

        var view = new Matrix4f();
        view.m00 = s.x;  view.m01 = s.y;  view.m02 = s.z;  view.m03 = -s.dot(eye);
        view.m10 = u.x;  view.m11 = u.y;  view.m12 = u.z;  view.m13 = -u.dot(eye);
        view.m20 = -f.x; view.m21 = -f.y; view.m22 = -f.z; view.m23 = f.dot(eye);
        view.m30 = 0;    view.m31 = 0;    view.m32 = 0;    view.m33 = 1;

        return view;
    }

    /**
     * Create a perspective projection matrix.
     */
    private Matrix4f createPerspectiveMatrix(float fovDegrees, float aspect, float near, float far) {
        float fovRad = (float) Math.toRadians(fovDegrees);
        float f = 1.0f / (float) Math.tan(fovRad / 2.0f);

        var proj = new Matrix4f();
        proj.m00 = f / aspect;
        proj.m11 = f;
        proj.m22 = (far + near) / (near - far);
        proj.m23 = (2 * far * near) / (near - far);
        proj.m32 = -1;
        proj.m33 = 0;

        return proj;
    }

    /**
     * Create a test sphere pattern in ESVT format.
     */
    private ESVTData createTestSphere(int depth) {
        var random = new Random(42);
        var tetree = new Tetree<>(new SequentialLongIDGenerator());
        var builder = new ESVTBuilder();

        // Create a sphere pattern centered in the unit cube [0,1]
        float center = 0.5f;
        float radius = 0.3f;

        int inserted = 0;
        int samples = 2000;

        for (int i = 0; i < samples; i++) {
            float x = random.nextFloat();
            float y = random.nextFloat();
            float z = random.nextFloat();

            float dx = x - center;
            float dy = y - center;
            float dz = z - center;
            float dist = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);

            if (dist <= radius) {
                // Scale to tetree coordinate space
                float scale = Constants.lengthAtLevel((byte) 0);
                tetree.insert(new Point3f(x * scale, y * scale, z * scale), (byte) depth, "Entity" + i);
                inserted++;
            }
        }

        System.out.println("Inserted " + inserted + " entities for sphere at depth " + depth);

        return builder.build(tetree);
    }

    /**
     * GPU/CPU parity test for a far-pointer model tree (Luciferase-8putk).
     *
     * <p>Builds an ESVTData with a far node at a NON-zero index (index 2, children at index 5)
     * so that relative != absolute — the structural case root-only trees hide.
     * Renders a 64×64 frame on GPU and compares against CPU ESVTTraversal, requiring
     * ≥ 95% ray agreement with tolerance 1e-4f.
     */
    @Test
    @DisplayName("GPU/CPU parity - far-pointer model (far node at non-zero index)")
    void testFarPointerModelParity() {
        Assumptions.assumeTrue(openclAvailable, "OpenCL not available");

        var farData = buildFarPointerParityData();
        System.out.println("Far-pointer parity data: " + farData.nodeCount() + " nodes, "
                           + farData.farPointerCount() + " far pointer(s)");

        var cameraPos = new Vector3f(2.0f, 2.0f, 2.0f);
        var lookAt = new Vector3f(0.5f, 0.5f, 0.5f);
        float fov = 60.0f;

        var result = runParityTestWithData(farData, cameraPos, lookAt, fov);

        System.out.println("\n=== Far-Pointer Model GPU/CPU Parity Test ===");
        result.printReport();

        assertTrue(result.accuracy >= ACCURACY_THRESHOLD,
                String.format("Far-pointer model accuracy %.2f%% below threshold %.2f%%",
                        result.accuracy * 100, ACCURACY_THRESHOLD * 100));
    }

    /**
     * Build ESVTData with a far node at index 2 (children at index 5, relative offset 3).
     * This tests the N>0 case where relative != absolute.
     */
    private ESVTData buildFarPointerParityData() {
        // 6-node tree:
        //   0: root (near, childMask=0x01, childPtr=2 => child at index 2)
        //   1: filler leaf
        //   2: far interior node (far=true, childMask=0x01, childPtr=0 => farPointers[0]=3)
        //   3: filler leaf
        //   4: filler leaf
        //   5: leaf child of node 2
        // CONVENTION: leafMask bits live in the PARENT node, not the leaf node itself.
        // ESVTBuilder.createNodes and both traversals' isChildLeaf() read the parent's leafMask.
        var nodes = new com.hellblazer.luciferase.esvt.core.ESVTNodeUnified[6];

        // Root: near interior — Morton child 0 (slot bit 0x01) at relative offset 2 → node[2] (interior)
        nodes[0] = new com.hellblazer.luciferase.esvt.core.ESVTNodeUnified();
        nodes[0].setChildMask(0x01);
        nodes[0].setChildPtr(2);
        // leafMask=0x00 (default): child node[2] is interior, not a leaf

        // Index 1: unreachable filler (no parent claims this slot)
        nodes[1] = new com.hellblazer.luciferase.esvt.core.ESVTNodeUnified();

        // Index 2: far interior — Morton child 0 resolves to node[5] via farPointers[0]=3
        // leafMask=0x01: parent marks Morton slot 0 (abs index 5) as a leaf
        nodes[2] = new com.hellblazer.luciferase.esvt.core.ESVTNodeUnified();
        nodes[2].setChildMask(0x01);
        nodes[2].setLeafMask(0x01); // bit 0: Morton child 0 at index 5 is a leaf
        nodes[2].setFar(true);
        nodes[2].setChildPtr(0); // farPointers[0]=3 → abs = 2 + 3 + popcount(0x01 & 0x00) = 5

        // Indices 3, 4: unreachable fillers (no parent marks these slots)
        nodes[3] = new com.hellblazer.luciferase.esvt.core.ESVTNodeUnified();
        nodes[4] = new com.hellblazer.luciferase.esvt.core.ESVTNodeUnified();

        // Index 5: leaf content node (parent node[2] marks it via leafMask bit 0)
        nodes[5] = new com.hellblazer.luciferase.esvt.core.ESVTNodeUnified();

        return ESVTData.builder()
                       .nodes(nodes)
                       .farPointers(new int[]{ 3 }) // relative offset: 5 - 2 = 3
                       .rootType(0)
                       .maxDepth(3)
                       .leafCount(4)
                       .internalCount(2)
                       .build();
    }

    /**
     * Run a parity test with explicitly supplied ESVTData.
     */
    private ParityResult runParityTestWithData(ESVTData data, Vector3f cameraPos, Vector3f lookAt, float fov) {
        var result = new ParityResult();

        try (var renderer = new ESVTOpenCLRenderer(FRAME_SIZE, FRAME_SIZE)) {
            renderer.initialize();
            renderer.uploadData(data);

            renderer.renderFrame(cameraPos, lookAt, fov);

            var resultBuffer = renderer.getResultBufferForTesting();
            var normalBuffer = renderer.getNormalBufferForTesting();

            var rays = generateRays(cameraPos, lookAt, fov, FRAME_SIZE, FRAME_SIZE);
            var cpuTraversal = new ESVTTraversal();
            var nodes = data.nodes();
            // Always pass both contours and farPointers via the 5-arg overload so that far nodes
            // (isFar()==true) are resolved correctly regardless of whether contours are present.
            // The 5-arg castRay tolerates null contours (delegates to the no-contour path internally).
            var contours = data.hasContours() ? data.contours() : null;
            var farPointers = data.hasFarPointers() ? data.farPointers() : null;

            result.totalRays = rays.size();

            for (int i = 0; i < rays.size(); i++) {
                var ray = rays.get(i);

                float gpuX = resultBuffer.get(i * 4);
                float gpuY = resultBuffer.get(i * 4 + 1);
                float gpuZ = resultBuffer.get(i * 4 + 2);
                float gpuDist = resultBuffer.get(i * 4 + 3);
                float gpuHitFlag = normalBuffer.get(i * 4 + 3);
                boolean gpuHit = gpuHitFlag > 0.5f;

                // Always use the 5-arg overload: if this is a far-pointer tree (farPointers != null)
                // the 3-arg shortcut would drop farPointers and throw IllegalStateException when
                // any ray reaches a far node (isFar()==true with null farPointer table).
                ESVTResult cpuResult = cpuTraversal.castRay(ray, nodes, contours, farPointers, 0);

                boolean matches = compareResults(gpuHit, gpuX, gpuY, gpuZ, gpuDist,
                        cpuResult, result, i, ray);
                if (matches) {
                    result.matches++;
                }
            }

            result.accuracy = (double) result.matches / result.totalRays;
        }

        return result;
    }

    /**
     * Result container for parity tests.
     */
    static class ParityResult {
        int totalRays;
        int matches;
        int hitMismatches;
        int positionMismatches;
        int distanceMismatches;
        int cpuHits;
        int gpuHits;
        /** Rays that both readers hit, at the same point and distance within the tolerance. */
        int agreedHits;
        double accuracy;
        ArrayList<String> mismatchDetails = new ArrayList<>();

        void printReport() {
            System.out.printf("Total rays: %d%n", totalRays);
            System.out.printf("Matching rays: %d (%.2f%%)%n", matches, accuracy * 100);
            System.out.printf("Hit mismatches: %d%n", hitMismatches);
            System.out.printf("Position mismatches: %d%n", positionMismatches);
            System.out.printf("Distance mismatches: %d%n", distanceMismatches);
        }
    }
}
