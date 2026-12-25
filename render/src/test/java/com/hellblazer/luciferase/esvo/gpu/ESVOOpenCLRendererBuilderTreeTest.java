/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.esvo.gpu;

import com.hellblazer.luciferase.esvo.core.ESVOOctreeData;
import com.hellblazer.luciferase.esvo.core.ESVORay;
import com.hellblazer.luciferase.esvo.core.ESVOTraversal;
import com.hellblazer.luciferase.esvo.core.OctreeBuilder;
import com.hellblazer.luciferase.esvt.builder.ContourFixtures;
import com.hellblazer.luciferase.sparse.gpu.AbstractOpenCLRenderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import com.hellblazer.luciferase.esvo.core.ESVONodeUnified;
import com.hellblazer.luciferase.esvo.core.ESVOResult;

import com.hellblazer.luciferase.geometry.Point3i;
import javax.vecmath.Vector3f;
import java.lang.reflect.Field;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The OpenCL ESVO kernel on trees {@link OctreeBuilder} wrote, against the CPU reader {@link ESVOTraversal}
 * (Luciferase-r8jrw).
 *
 * <p>The builder writes no contour pointer: every node has contour pointer 0, voxels included. The kernel counted a
 * node a hit only when its contour pointer was not 0, so on a builder tree it hit nothing. It reads the leaf mask of
 * the node as well now: a node with no children and the leaf mask 0xFF is a voxel.
 *
 * <p>The kernel is compared with the reader on the hit, the hit point, the distance and the normal of every ray, not on
 * the lit pixels only, and on deep trees: the scatter scenes at depth 8, 9 and 10 put up to seven siblings on the path
 * of a ray at every level, which the old kernel's stack (one entry per pending child, 16 of them) could not hold.
 *
 * <p>The CPU half (the hit condition on the node words the builder writes) runs everywhere. The kernel runs only
 * with {@code RUN_GPU_TESTS=true} on a machine with an OpenCL device.
 */
class ESVOOpenCLRendererBuilderTreeTest {

    private static final int SIZE = 64;

    /** The rays the renderer sent to the kernel in its last frame (the renderer is final, so by reflection). */
    private static FloatBuffer raysOf(ESVOOpenCLRenderer renderer) throws ReflectiveOperationException {
        Field field = AbstractOpenCLRenderer.class.getDeclaredField("cpuRayBuffer");
        field.setAccessible(true);
        return ((FloatBuffer) field.get(renderer)).duplicate();
    }

    private static ESVOOctreeData build(int lo, int hi, int depth) {
        try (var builder = new OctreeBuilder(depth)) {
            // hi < 0: a sphere of radius -hi voxels in the middle of the tree instead of a block
            var voxels = hi < 0 ? ContourFixtures.sphere(1 << (depth - 1), 1 << (depth - 1), 1 << (depth - 1), -hi)
                                : ContourFixtures.block(lo, hi, lo, hi, lo, hi);
            return builder.buildFromVoxels(voxels, depth);
        }
    }

    /** The builder writes contour pointer 0 on every node, so the kernel's contour test alone sees no voxel. */
    @Test
    void theBuilderWritesNoContourPointerOnAnyNode() {
        var data = build(8, 24, 5);
        int voxels = 0, withContour = 0;
        for (var node : data.nodes()) {
            if ((node.getChildMask() == 0) && node.getLeafMask() == 0xFF) {
                voxels++;
            }
            if (node.getContourDescriptor() != 0) {
                withContour++;
            }
        }
        assertTrue(voxels > 0, "the tree has voxel nodes");
        assertTrue(withContour == 0, withContour + " nodes have a contour pointer");
    }

    /** A scene the kernel is compared on. */
    private record Scene(String name, int depth, Supplier<ESVOOctreeData> data) {}

    private static ESVOOctreeData of(List<Point3i> voxels, int depth) {
        try (var builder = new OctreeBuilder(depth)) {
            return builder.buildFromVoxels(voxels, depth);
        }
    }

    /**
     * Hollow spheres scattered over a tree of the given depth, from a fixed seed: every level of the tree has most
     * of its eight children, so a ray passes many siblings at each level.
     */
    private static ESVOOctreeData scatter(int depth, int count, int seed) {
        int size = 1 << depth;
        float radius = size / 48.0f;
        var random = new Random(seed);
        var voxels = new LinkedHashSet<Point3i>();
        for (int i = 0; i < count; i++) {
            int cx = (int) (radius + 2 + random.nextFloat() * (size - 2 * radius - 4));
            int cy = (int) (radius + 2 + random.nextFloat() * (size - 2 * radius - 4));
            int cz = (int) (radius + 2 + random.nextFloat() * (size - 2 * radius - 4));
            for (var v : ContourFixtures.sphere(cx, cy, cz, radius)) {
                float d = (float) Math.sqrt((v.x - cx) * (v.x - cx) + (v.y - cy) * (v.y - cy) + (v.z - cz) * (v.z - cz));
                if (d > radius - 1.5f) {
                    voxels.add(v);
                }
            }
        }
        return of(new ArrayList<>(voxels), depth);
    }

    private static List<Scene> scenes() {
        return List.of(new Scene("block [8,24)", 5, () -> build(8, 24, 5)),
                       new Scene("block [4,60)", 6, () -> build(4, 60, 6)),
                       new Scene("sphere r14", 5, () -> build(0, -14, 5)),
                       new Scene("scatter 150", 8, () -> scatter(8, 150, 8)),
                       new Scene("scatter 150", 9, () -> scatter(9, 150, 9)),
                       new Scene("scatter 150", 10, () -> scatter(10, 150, 10)));
    }

    /**
     * Two of the three components of the cell-relative hit point are as large as each other (within 1e-4 voxel): the
     * normal is the face the point is nearest to, and a float rounding picks either of the two.
     */
    private static boolean tied(ESVOResult reader, int depth) {
        float cell = 1.0f / (1 << depth);
        float cx = (float) (Math.floor(reader.x / cell) + 0.5) * cell, cy = (float) (Math.floor(reader.y / cell) + 0.5) * cell,
              cz = (float) (Math.floor(reader.z / cell) + 0.5) * cell;
        float[] a = { Math.abs(reader.x - cx), Math.abs(reader.y - cy), Math.abs(reader.z - cz) };
        java.util.Arrays.sort(a);
        return a[2] - a[1] < 1e-4f * cell;
    }

    /** What the kernel did on one view, against the reader. */
    private record View(int readerHits, int agreed, int kernelOnly, float worstPoint, float worstDistance, int normalMismatches,
                        int normalTies, int overflowed) {}

    private static View compare(ESVOOpenCLRenderer renderer, ESVOTraversal.Tree tree, int depth, int pixels) throws ReflectiveOperationException {
        var image = renderer.getOutputImage();
        var rays = raysOf(renderer);
        var results = renderer.getResultBufferForTesting();
        var normals = renderer.getNormalBufferForTesting();
        int readerHits = 0, agreed = 0, kernelOnly = 0, mismatches = 0, ties = 0;
        float worstPoint = 0, worstDistance = 0;
        float span = 8.0f;
        for (int i = 0; i < pixels; i++) {
            int b = i * 8;
            var ray = new ESVORay(rays.get(b), rays.get(b + 1), rays.get(b + 2), rays.get(b + 3) * span, rays.get(b + 4) * span,
                                  rays.get(b + 5) * span);
            var reader = ESVOTraversal.castRay(ray, tree);
            int r = image.get(i * 4) & 0xFF, g = image.get(i * 4 + 1) & 0xFF, bl = image.get(i * 4 + 2) & 0xFF;
            boolean lit = !(r == 20 && g == 20 && bl == 30);
            readerHits += reader.hit ? 1 : 0;
            agreed += reader.hit && lit ? 1 : 0;
            kernelOnly += !reader.hit && lit ? 1 : 0;
            if (reader.hit && lit) {
                float kx = results.get(i * 4), ky = results.get(i * 4 + 1), kz = results.get(i * 4 + 2), kt = results.get(i * 4 + 3);
                // the reader clamps its hit point into the voxel, so a point on a voxel face differs by about EPSILON
                worstPoint = Math.max(worstPoint, Math.max(Math.abs(kx - reader.x), Math.max(Math.abs(ky - reader.y), Math.abs(kz - reader.z))));
                worstDistance = Math.max(worstDistance, Math.abs(kt - reader.t * span));
                float nx = normals.get(i * 4), ny = normals.get(i * 4 + 1), nz = normals.get(i * 4 + 2);
                if (nx != reader.nx || ny != reader.ny || nz != reader.nz) {
                    if (tied(reader, depth)) {
                        ties++;
                    } else {
                        mismatches++;
                    }
                }
            }
        }
        return new View(readerHits, agreed, kernelOnly, worstPoint, worstDistance, mismatches, ties, renderer.overflowedRays());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true", disabledReason = "needs an OpenCL device; set RUN_GPU_TESTS=true")
    void theKernelHitsWhereTheReaderDoesOnBuilderTrees() throws Exception {
        if (!ESVOOpenCLRenderer.isOpenCLAvailable()) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "no OpenCL device");
        }
        var failures = new ArrayList<String>();
        var cameras = new Vector3f[] { new Vector3f(1.25f, 1.15f, 1.05f), new Vector3f(-0.8f, 0.45f, 0.9f),
                                       new Vector3f(0.55f, -0.8f, 0.35f) };
        int worstPixels = 0, views = 0, overflowed = 0, mismatches = 0;
        float worstPoint = 0, worstDistance = 0;
        for (var scene : scenes()) {
            var data = scene.data().get();
            var tree = ESVOTraversal.Tree.of(data);
            int size = scene.depth() >= 8 ? 128 : SIZE;
            try (var renderer = new ESVOOpenCLRenderer(size, size)) {
                renderer.initialize();
                renderer.uploadData(data);
                for (var eye : cameras) {
                    renderer.renderFrame(eye, new Vector3f(0.5f, 0.5f, 0.5f), 40.0f);
                    var view = compare(renderer, tree, scene.depth(), size * size);
                    System.out.printf("OPENCL_BUILDER_PARITY %s depth %d nodes %d far pointers %d eye %s: reader hits %d, kernel agreed %d, "
                                      + "kernel-only %d, worst point %.2e, worst distance %.2e, normal mismatches %d (ties %d), overflowed %d%n",
                                      scene.name(), scene.depth(), data.getNodeCount(), data.getFarPointers().length, eye,
                                      view.readerHits(), view.agreed(), view.kernelOnly(), view.worstPoint(), view.worstDistance(),
                                      view.normalMismatches(), view.normalTies(), view.overflowed());
                    views++;
                    overflowed += view.overflowed();
                    mismatches += view.normalMismatches();
                    worstPoint = Math.max(worstPoint, view.worstPoint());
                    worstDistance = Math.max(worstDistance, view.worstDistance());
                    worstPixels = Math.max(worstPixels, Math.max(view.readerHits() - view.agreed(), view.kernelOnly()));
                    var where = scene.name() + " depth " + scene.depth() + " eye " + eye;
                    if (view.readerHits() < 100) {
                        failures.add(where + ": only " + view.readerHits() + " reader hits");
                    }
                    // none missed and none extra: 0 is what the kernel measures on every view of every scene
                    if (view.readerHits() != view.agreed() || view.kernelOnly() != 0) {
                        failures.add(where + ": kernel lights " + view.agreed() + " of " + view.readerHits() + " reader hits and "
                                     + view.kernelOnly() + " more");
                    }
                    if (view.worstPoint() > 2e-3f || view.worstDistance() > 2e-2f) {
                        failures.add(where + ": hit point off by " + view.worstPoint() + ", distance by " + view.worstDistance());
                    }
                    if (view.normalMismatches() > 0) {
                        failures.add(where + ": " + view.normalMismatches() + " normals differ");
                    }
                    if (view.overflowed() > 0) {
                        failures.add(where + ": " + view.overflowed() + " rays overflowed the kernel stack");
                    }
                }
            }
        }
        System.out.printf("OPENCL_BUILDER_PARITY over %d views: worst pixel difference %d, worst point %.2e, worst distance %.2e, "
                          + "normal mismatches %d, overflowed rays %d%n", views, worstPixels, worstPoint, worstDistance, mismatches, overflowed);
        assertTrue(failures.isEmpty(), String.join("; ", failures));
    }

    /** A frame whose pixel count is no multiple of the work group size is dispatched one work item per pixel. */
    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true", disabledReason = "needs an OpenCL device; set RUN_GPU_TESTS=true")
    void aFrameOfAnOddSizeIsCastWhole() throws Exception {
        if (!ESVOOpenCLRenderer.isOpenCLAvailable()) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "no OpenCL device");
        }
        var data = build(8, 24, 5);
        try (var renderer = new ESVOOpenCLRenderer(61, 37)) {
            renderer.initialize();
            renderer.uploadData(data);
            renderer.renderFrame(new Vector3f(1.25f, 1.15f, 1.05f), new Vector3f(0.5f, 0.5f, 0.5f), 40.0f);
            var view = compare(renderer, ESVOTraversal.Tree.of(data), 5, 61 * 37);

            assertTrue(view.readerHits() > 100, "only " + view.readerHits() + " reader hits");
            assertTrue(view.agreed() == view.readerHits() && view.kernelOnly() == 0, view.toString());
        }
    }

    /** A tree of no node: nothing to hit, and the renderer says so instead of failing. */
    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true", disabledReason = "needs an OpenCL device; set RUN_GPU_TESTS=true")
    void anEmptyTreeShowsNothing() throws Exception {
        if (!ESVOOpenCLRenderer.isOpenCLAvailable()) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "no OpenCL device");
        }
        var data = new ESVOOctreeData(64);
        try (var renderer = new ESVOOpenCLRenderer(32, 32)) {
            renderer.initialize();
            renderer.uploadData(data);
            renderer.renderFrame(new Vector3f(1.25f, 1.15f, 1.05f), new Vector3f(0.5f, 0.5f, 0.5f), 40.0f);
            var view = compare(renderer, ESVOTraversal.Tree.of(data), 1, 32 * 32);
            assertEquals(0, view.readerHits(), "the reader hits nothing in an empty tree");
            assertEquals(0, view.kernelOnly(), "the kernel hits nothing in an empty tree");
        }
    }

    /**
     * A root with no children is nothing to hit, whatever its leaf mask says: a voxel is a child of a node, so the reader
     * (and now the kernel) does not take the root for one.
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true", disabledReason = "needs an OpenCL device; set RUN_GPU_TESTS=true")
    void aRootOnlyTreeShowsNothing() throws Exception {
        if (!ESVOOpenCLRenderer.isOpenCLAvailable()) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "no OpenCL device");
        }
        var data = new ESVOOctreeData(64);
        var root = new ESVONodeUnified();
        root.setLeafMask(0xFF);
        root.setValid(true);
        data.setNode(0, root);
        data.updateStatistics();
        try (var renderer = new ESVOOpenCLRenderer(32, 32)) {
            renderer.initialize();
            renderer.uploadData(data);
            renderer.renderFrame(new Vector3f(1.25f, 1.15f, 1.05f), new Vector3f(0.5f, 0.5f, 0.5f), 40.0f);
            var view = compare(renderer, ESVOTraversal.Tree.of(data), 1, 32 * 32);
            assertEquals(0, view.readerHits(), "the reader hits nothing in a root with no children");
            assertEquals(0, view.kernelOnly(), "the kernel hits nothing either");
        }
    }

    /** The smallest tree the builder writes with a voxel: the root and one voxel, which is the whole octant it is in. */
    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true", disabledReason = "needs an OpenCL device; set RUN_GPU_TESTS=true")
    void aTreeOfOneVoxelIsOneOctant() throws Exception {
        if (!ESVOOpenCLRenderer.isOpenCLAvailable()) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "no OpenCL device");
        }
        var data = of(List.of(new Point3i(1, 0, 1)), 1);
        assertEquals(2, data.getNodeCount(), "the root and the voxel");
        try (var renderer = new ESVOOpenCLRenderer(64, 64)) {
            renderer.initialize();
            renderer.uploadData(data);
            renderer.renderFrame(new Vector3f(1.25f, 1.15f, 1.05f), new Vector3f(0.5f, 0.5f, 0.5f), 40.0f);
            var view = compare(renderer, ESVOTraversal.Tree.of(data), 1, 64 * 64);
            assertTrue(view.readerHits() > 100, "the reader hits the octant on " + view.readerHits() + " rays");
            assertEquals(view.readerHits(), view.agreed(), "the kernel lights the pixels the reader hits");
            assertEquals(0, view.kernelOnly(), "the kernel lights nothing else");
            assertTrue(view.worstPoint() < 2e-3f && view.worstDistance() < 2e-2f, "hit point " + view.worstPoint() + ", distance " + view.worstDistance());
            assertEquals(0, view.normalMismatches(), "normals");
        }
    }

    /**
     * A sparse deep tree read back from a file: the file stores no depth, and {@code updateStatistics} used to estimate
     * it as {@code ceil(log8(nodes))}, 6 for the 50 000 nodes of this plate of 200 x 200 x 2 voxels in a 12-level tree.
     * The kernel takes a node at {@code maxDepth} for a leaf, so it stopped 6 levels above the voxels and lit nothing.
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true", disabledReason = "needs an OpenCL device; set RUN_GPU_TESTS=true")
    void aDeserializedSparseDeepTreeIsRenderedToItsFullDepth(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        if (!ESVOOpenCLRenderer.isOpenCLAvailable()) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "no OpenCL device");
        }
        var built = of(ContourFixtures.block(1948, 2148, 1948, 2148, 2047, 2049), 12);
        var file = dir.resolve("deep.esvo");
        new com.hellblazer.luciferase.esvo.io.ESVOSerializer().serialize(built, file);
        var data = new com.hellblazer.luciferase.esvo.io.ESVODeserializer().deserialize(file);
        assertEquals(12, data.maxDepth(), "the depth the renderer is given");
        float c = 0.5f;
        try (var renderer = new ESVOOpenCLRenderer(129, 129)) {
            renderer.initialize();
            renderer.uploadData(data);
            renderer.renderFrame(new Vector3f(c, c, -0.6f), new Vector3f(c, c, c), 40.0f);
            var view = compare(renderer, ESVOTraversal.Tree.of(data), 12, 129 * 129);
            System.out.printf("OPENCL_BUILDER_PARITY deserialized sparse deep tree: reader hits %d, kernel agreed %d, kernel-only %d%n",
                              view.readerHits(), view.agreed(), view.kernelOnly());
            assertTrue(view.readerHits() >= 9, "the reader hits the plate on " + view.readerHits() + " rays");
            assertEquals(view.readerHits(), view.agreed(), "the kernel lights the pixels the reader hits");
            assertEquals(0, view.kernelOnly());
            assertEquals(0, view.normalMismatches());
        }
    }

    /** A chain of {@code length} nodes below the root, one child in slot 0 each, the last a voxel. */
    private static ESVOOctreeData chain(int length) {
        var data = new ESVOOctreeData(1 << 16);
        for (int i = 0; i < length; i++) {
            data.setNode(i, new ESVONodeUnified((byte) 0, (byte) 1, false, 1, (byte) 0, 0));
        }
        data.setNode(length, new ESVONodeUnified((byte) 0xFF, (byte) 0, false, 0, (byte) 0, 0));
        data.updateStatistics();
        return data;
    }

    /** A tree the kernel cannot walk is refused when it is uploaded, with the reason, and the last upload is left as it was. */
    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true", disabledReason = "needs an OpenCL device; set RUN_GPU_TESTS=true")
    void aTreeTheKernelCannotWalkIsRefusedAtUpload() throws Exception {
        if (!ESVOOpenCLRenderer.isOpenCLAvailable()) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "no OpenCL device");
        }
        var good = build(8, 24, 5);
        try (var renderer = new ESVOOpenCLRenderer(32, 32)) {
            renderer.initialize();
            renderer.uploadData(good);
            var deep = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> renderer.uploadData(chain(30)));
            assertTrue(deep.getMessage().contains("30 levels"), deep.getMessage());

            var bad = new ESVOOctreeData(64);
            bad.setNode(0, new ESVONodeUnified((byte) 0, (byte) 3, false, 1, (byte) 0, 0));      // children at 1 and 2
            bad.setNode(1, new ESVONodeUnified((byte) 0xFF, (byte) 0, false, 0, (byte) 0, 0));   // there is no node 2
            var edge = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> renderer.uploadData(bad));
            assertTrue(edge.getMessage().contains("lead to no node"), edge.getMessage());

            renderer.renderFrame(new Vector3f(1.25f, 1.15f, 1.05f), new Vector3f(0.5f, 0.5f, 0.5f), 40.0f);
            var view = compare(renderer, ESVOTraversal.Tree.of(good), 5, 32 * 32);
            assertTrue(view.readerHits() > 100 && view.agreed() == view.readerHits(), "the tree uploaded before the refusals is still the one drawn");
        }
    }

    /**
     * The kernel reads nothing outside {@code octree[]} and {@code farPointers[]}: a child that is no node and a far entry
     * the table lacks flag the ray (status 3) and show no hit. The host refuses such a tree, so the test reaches the
     * upload below the check, with the counts the check would have refused.
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true", disabledReason = "needs an OpenCL device; set RUN_GPU_TESTS=true")
    void theKernelFlagsAnIndexTheTreeDoesNotHave() throws Exception {
        if (!ESVOOpenCLRenderer.isOpenCLAvailable()) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "no OpenCL device");
        }
        var noChild = new ESVOOctreeData(64);
        noChild.setNode(0, new ESVONodeUnified((byte) 0, (byte) 3, false, 1, (byte) 0, 0));      // children at 1 and 2, there is no node 2
        noChild.setNode(1, new ESVONodeUnified((byte) 0xFF, (byte) 0, false, 0, (byte) 0, 0));
        var noEntry = new ESVOOctreeData(64);
        noEntry.setNode(0, new ESVONodeUnified((byte) 0, (byte) 1, true, 5, (byte) 0, 0));       // far entry 5 of a table of none
        noEntry.setNode(1, new ESVONodeUnified((byte) 0xFF, (byte) 0, false, 0, (byte) 0, 0));
        var upload = ESVOOpenCLRenderer.class.getDeclaredMethod("uploadDataBuffers", ESVOOctreeData.class);
        upload.setAccessible(true);
        var nodeCount = AbstractOpenCLRenderer.class.getDeclaredField("nodeCount");
        var maxDepth = AbstractOpenCLRenderer.class.getDeclaredField("maxDepth");
        nodeCount.setAccessible(true);
        maxDepth.setAccessible(true);
        for (var data : List.of(noChild, noEntry)) {
            try (var renderer = new ESVOOpenCLRenderer(32, 32)) {
                renderer.initialize();
                nodeCount.setInt(renderer, data.getNodeCount());
                maxDepth.setInt(renderer, 5);
                upload.invoke(renderer, data);
                renderer.renderFrame(new Vector3f(1.25f, 1.15f, 1.05f), new Vector3f(0.5f, 0.5f, 0.5f), 40.0f);
                int litFlagged = 0, lit = 0;
                var image = renderer.getOutputImage();
                var normals = renderer.getNormalBufferForTesting();
                for (int i = 0; i < 32 * 32; i++) {
                    boolean background = (image.get(i * 4) & 0xFF) == 20 && (image.get(i * 4 + 1) & 0xFF) == 20 && (image.get(i * 4 + 2) & 0xFF) == 30;
                    lit += background ? 0 : 1;
                    litFlagged += !background && normals.get(i * 4 + 3) == 3.0f ? 1 : 0;
                }
                System.out.printf("OPENCL_BUILDER_PARITY invalid index: invalid rays %d, overflowed %d, lit %d, lit and flagged %d%n",
                                  renderer.invalidRays(), renderer.overflowedRays(), lit, litFlagged);
                assertTrue(renderer.invalidRays() > 100, "the rays that go into the cube are flagged: " + renderer.invalidRays());
                assertEquals(0, renderer.overflowedRays());
                assertEquals(0, litFlagged, "a flagged ray shows no hit");
            }
        }
    }
}
