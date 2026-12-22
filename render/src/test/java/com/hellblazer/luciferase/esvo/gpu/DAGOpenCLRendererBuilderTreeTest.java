package com.hellblazer.luciferase.esvo.gpu;

import com.hellblazer.luciferase.esvo.core.ESVOOctreeData;
import com.hellblazer.luciferase.esvo.core.ESVORay;
import com.hellblazer.luciferase.esvo.core.ESVOTraversal;
import com.hellblazer.luciferase.esvo.core.OctreeBuilder;
import com.hellblazer.luciferase.esvo.dag.DAGBuilder;
import com.hellblazer.luciferase.esvt.builder.ContourFixtures;
import com.hellblazer.luciferase.sparse.gpu.AbstractOpenCLRenderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import javax.vecmath.Vector3f;
import java.lang.reflect.Field;
import java.nio.FloatBuffer;
import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The OpenCL DAG kernel on a DAG built from the output of {@link OctreeBuilder}, against the CPU reader of the tree the
 * DAG was built from (Luciferase-r8jrw).
 *
 * <p>The kernel decoded a node descriptor with the 8-bit child mask and 24-bit child pointer of an older layout, took
 * {@code childPtr + octant} as the index of a child where the DAG keeps the node indices in a child-pointer array that
 * it never read (the renderer passed a one-uint dummy), read rays with a struct stride the host does not write and
 * wrote a result struct where the host reads four floats. Runs only with {@code RUN_GPU_TESTS=true} on a machine with
 * an OpenCL device.
 */
class DAGOpenCLRendererBuilderTreeTest {

    private static final int SIZE = 64;

    private static FloatBuffer raysOf(DAGOpenCLRenderer renderer) throws ReflectiveOperationException {
        Field field = AbstractOpenCLRenderer.class.getDeclaredField("cpuRayBuffer");
        field.setAccessible(true);
        return ((FloatBuffer) field.get(renderer)).duplicate();
    }

    private static ESVOOctreeData tree(java.util.List<com.hellblazer.luciferase.geometry.Point3i> voxels, int depth) {
        try (var builder = new OctreeBuilder(depth)) {
            return builder.buildFromVoxels(voxels, depth);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true", disabledReason = "needs an OpenCL device; set RUN_GPU_TESTS=true")
    void theKernelHitsWhereTheReaderDoesOnADagOfABuilderTree() throws Exception {
        if (!DAGOpenCLRenderer.isOpenCLAvailable()) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "no OpenCL device");
        }
        var scenes = new Object[][] { { "block [8,24) d5", ContourFixtures.block(8, 24, 8, 24, 8, 24), 5 },
                                      { "block [4,60) d6", ContourFixtures.block(4, 60, 4, 60, 4, 60), 6 },
                                      { "sphere r14 d5", ContourFixtures.sphere(16, 16, 16, 14), 5 } };
        var cameras = new Vector3f[] { new Vector3f(1.25f, 1.15f, 1.05f), new Vector3f(-0.8f, 0.45f, 0.9f),
                                       new Vector3f(0.55f, -0.8f, 0.35f) };
        var failures = new ArrayList<String>();
        int views = 0, worstPixels = 0, overflowed = 0;
        float worstPoint = 0, worstDistance = 0;
        for (var scene : scenes) {
            @SuppressWarnings("unchecked")
            var voxels = (java.util.List<com.hellblazer.luciferase.geometry.Point3i>) scene[1];
            var source = tree(voxels, (Integer) scene[2]);
            var dag = DAGBuilder.from(source).build();
            var reader = ESVOTraversal.Tree.of(source);
            try (var renderer = new DAGOpenCLRenderer(SIZE, SIZE)) {
                renderer.initialize();
                renderer.uploadData(dag);
                for (var eye : cameras) {
                    renderer.renderFrame(eye, new Vector3f(0.5f, 0.5f, 0.5f), 40.0f);
                    var rays = raysOf(renderer);
                    var results = renderer.getResultBufferForTesting();
                    int readerHits = 0, agreed = 0, kernelOnly = 0;
                    float point = 0, distance = 0;
                    float span = 8.0f;
                    for (int i = 0; i < SIZE * SIZE; i++) {
                        int b = i * 8;
                        var hit = ESVOTraversal.castRay(new ESVORay(rays.get(b), rays.get(b + 1), rays.get(b + 2), rays.get(b + 3) * span,
                                                                    rays.get(b + 4) * span, rays.get(b + 5) * span), reader);
                        float kt = results.get(i * 4 + 3);
                        boolean lit = kt >= 0;
                        readerHits += hit.hit ? 1 : 0;
                        agreed += hit.hit && lit ? 1 : 0;
                        kernelOnly += !hit.hit && lit ? 1 : 0;
                        if (hit.hit && lit) {
                            point = Math.max(point, Math.max(Math.abs(results.get(i * 4) - hit.x),
                                                             Math.max(Math.abs(results.get(i * 4 + 1) - hit.y), Math.abs(results.get(i * 4 + 2) - hit.z))));
                            distance = Math.max(distance, Math.abs(kt - hit.t * span));
                        }
                    }
                    System.out.printf("OPENCL_DAG_PARITY %s eye %s: DAG %d nodes of %d, reader hits %d, kernel agreed %d, kernel-only %d, "
                                      + "worst point %.2e, worst distance %.2e, overflowed %d%n", scene[0], eye, dag.nodes().length,
                                      source.getNodeCount(), readerHits, agreed, kernelOnly, point, distance, renderer.overflowedRays());
                    views++;
                    worstPixels = Math.max(worstPixels, Math.max(readerHits - agreed, kernelOnly));
                    worstPoint = Math.max(worstPoint, point);
                    worstDistance = Math.max(worstDistance, distance);
                    overflowed += renderer.overflowedRays();
                    var where = scene[0] + " eye " + eye;
                    if (readerHits < 100) {
                        failures.add(where + ": only " + readerHits + " reader hits");
                    }
                    if (readerHits != agreed || kernelOnly != 0) {
                        failures.add(where + ": kernel lights " + agreed + " of " + readerHits + " reader hits and " + kernelOnly + " more");
                    }
                    if (point > 2e-3f || distance > 2e-2f) {
                        failures.add(where + ": hit point off by " + point + ", distance by " + distance);
                    }
                    if (renderer.overflowedRays() > 0) {
                        failures.add(where + ": " + renderer.overflowedRays() + " rays overflowed the stack");
                    }
                }
            }
        }
        System.out.printf("OPENCL_DAG_PARITY over %d views: worst pixel difference %d, worst point %.2e, worst distance %.2e, overflowed rays %d%n",
                          views, worstPixels, worstPoint, worstDistance, overflowed);
        assertTrue(failures.isEmpty(), String.join("; ", failures));
        assertEquals(0, overflowed);
    }

    /**
     * A DAG with far more child-pointer entries than a 14-bit pointer addresses (the pointer is an offset from the base of
     * the page of the node, Luciferase-r8jrw): the kernel lights the pixels the reader of the source tree does, and none it
     * does not, with the single-ray kernel and with the batch kernel. 1024 x 1024 rays because the voxels are a thousandth
     * of the cube each.
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true", disabledReason = "needs an OpenCL device; set RUN_GPU_TESTS=true")
    void theKernelHitsWhereTheReaderDoesOnADagWithManyPages() throws Exception {
        if (!DAGOpenCLRenderer.isOpenCLAvailable()) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "no OpenCL device");
        }
        for (int count : new int[] { 20_000, 100_000 }) {
            for (boolean batch : new boolean[] { false, true }) {
                scatterOnTheKernel(count, batch);
            }
        }
    }

    private static void scatterOnTheKernel(int count, boolean batch) throws Exception {
        var voxels = com.hellblazer.luciferase.esvo.dag.io.DAGFileChildPointersTest.scattered(count, 10, count);
        var source = tree(voxels, 10);
        var dag = DAGBuilder.from(source).build();
        assertTrue(dag.getChildPointers().length > (1 << 15) && dag.getPageBases().length > 10,
                   "entries " + dag.getChildPointers().length + ", pages " + dag.getPageBases().length);
        var reader = ESVOTraversal.Tree.of(source);
        int size = 1024;
        try (var renderer = new DAGOpenCLRenderer(size, size)) {
            renderer.initialize();
            renderer.uploadData(dag);
            if (batch) {
                // the kernel choice is made from the coherence of the rays every few frames: pin the batch kernel for the frame
                for (var entry : new Object[][] { { "useBatchKernel", true }, { "currentRaysPerItem", 8 }, { "coherenceSampleInterval", Integer.MAX_VALUE } }) {
                    Field field = DAGOpenCLRenderer.class.getDeclaredField((String) entry[0]);
                    field.setAccessible(true);
                    if (field.getType() == boolean.class) {
                        field.setBoolean(renderer, (Boolean) entry[1]);
                    } else {
                        field.setInt(renderer, (Integer) entry[1]);
                    }
                }
            }
            renderer.renderFrame(new Vector3f(1.25f, 1.15f, 1.05f), new Vector3f(0.5f, 0.5f, 0.5f), 40.0f);
            Field chosen = DAGOpenCLRenderer.class.getDeclaredField("useBatchKernel");
            chosen.setAccessible(true);
            assertEquals(batch, chosen.getBoolean(renderer), "the kernel the frame ran with is the one the test chose");
            var rays = raysOf(renderer);
            var results = renderer.getResultBufferForTesting();
            float span = 8.0f;
            int lit = 0, checked = 0, readerHits = 0, agreed = 0, kernelOnly = 0, kernelOnlyOnAVoxel = 0;
            float point = 0, distance = 0;
            var inScene = new java.util.HashSet<>(voxels);
            for (int i = 0; i < size * size; i++) {
                boolean kernelLit = results.get(i * 4 + 3) >= 0;
                lit += kernelLit ? 1 : 0;
                if (!kernelLit && i % 5 != 0) {
                    continue;                                   // every fifth pixel, and every pixel the kernel lit
                }
                int b = i * 8;
                var hit = ESVOTraversal.castRay(new ESVORay(rays.get(b), rays.get(b + 1), rays.get(b + 2), rays.get(b + 3) * span,
                                                            rays.get(b + 4) * span, rays.get(b + 5) * span), reader);
                checked++;
                readerHits += hit.hit ? 1 : 0;
                agreed += hit.hit && kernelLit ? 1 : 0;
                if (!hit.hit && kernelLit) {
                    kernelOnly++;
                    // a ray that grazes the edge of a voxel (cells of 1/1024) can be a hit for the kernel and a miss for the reader, both
                    // in float; the hit point the kernel reports must still be on a voxel of the scene
                    kernelOnlyOnAVoxel += onAVoxel(inScene, 10, results.get(i * 4), results.get(i * 4 + 1), results.get(i * 4 + 2)) ? 1 : 0;
                }
                if (hit.hit && kernelLit) {
                    point = Math.max(point, Math.max(Math.abs(results.get(i * 4) - hit.x),
                                                     Math.max(Math.abs(results.get(i * 4 + 1) - hit.y), Math.abs(results.get(i * 4 + 2) - hit.z))));
                    distance = Math.max(distance, Math.abs(results.get(i * 4 + 3) - hit.t * span));
                }
            }
            System.out.printf("OPENCL_DAG_PAGES %d voxels, %s kernel: %d nodes, %d entries, %d pages; kernel lit %d, checked %d, reader hits %d, "
                              + "agreed %d, kernel-only %d, worst point %.2e, worst distance %.2e, invalid %d, overflowed %d%n", count,
                              batch ? "batch" : "single-ray", dag.nodeCount(), dag.getChildPointers().length, dag.getPageBases().length, lit,
                              checked, readerHits, agreed, kernelOnly, point, distance, renderer.invalidRays(), renderer.overflowedRays());
            assertTrue(lit > 1000, "the kernel lights pixels: " + lit);
            assertEquals(readerHits, agreed, "every pixel the reader hits, the kernel lights");
            assertEquals(kernelOnly, kernelOnlyOnAVoxel, "a pixel the kernel lights and the reader misses is a graze: its hit point is on a voxel");
            // The bound is 4 times the rate measured on one device, the Apple OpenCL GPU of the laptop this was written on: 5 of
            // 36,986 lit with 20,000 voxels and 21 of 170,653 with 100,000, about 1 in 8,000 (0 of 36,986 would be exact). Another
            // device may graze more or less; a tolerance for it is set from a measurement on it, with the device named.
            assertTrue(kernelOnly <= Math.max(20, lit / 2000), "grazing rays only: " + kernelOnly + " of " + lit);
            assertTrue(point < 2e-3f && distance < 2e-2f, "hit point off by " + point + ", distance by " + distance);
            assertEquals(0, renderer.invalidRays());
            assertEquals(0, renderer.overflowedRays());
        }
    }

    /** Whether (x, y, z) in the unit cube is on a voxel of {@code voxels} of a tree of the given depth, to a millionth of the cube. */
    private static boolean onAVoxel(java.util.Set<com.hellblazer.luciferase.geometry.Point3i> voxels, int depth, float x, float y, float z) {
        double scale = 1 << depth, eps = 1e-6;
        for (int dx = -1; dx <= 1; dx += 2) {
            for (int dy = -1; dy <= 1; dy += 2) {
                for (int dz = -1; dz <= 1; dz += 2) {
                    var cell = new com.hellblazer.luciferase.geometry.Point3i((int) Math.floor((x + dx * eps) * scale), (int) Math.floor((y + dy * eps) * scale),
                                                                              (int) Math.floor((z + dz * eps) * scale));
                    if (voxels.contains(cell)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** A chain of {@code length} nodes below the root, one child in slot 0 each, the last a voxel. */
    private static ESVOOctreeData chain(int length) {
        var data = new ESVOOctreeData(1 << 16);
        for (int i = 0; i < length; i++) {
            data.setNode(i, new com.hellblazer.luciferase.esvo.core.ESVONodeUnified((byte) 0, (byte) 1, false, 1, (byte) 0, 0));
        }
        data.setNode(length, new com.hellblazer.luciferase.esvo.core.ESVONodeUnified((byte) 0xFF, (byte) 0, false, 0, (byte) 0, 0));
        data.updateStatistics();
        return data;
    }

    /** The DAG with its child-pointer table (getChildPointers) replaced. */
    private static com.hellblazer.luciferase.esvo.dag.DAGOctreeData withPointers(com.hellblazer.luciferase.esvo.dag.DAGOctreeData dag, int[] pointers) {
        return (com.hellblazer.luciferase.esvo.dag.DAGOctreeData) java.lang.reflect.Proxy.newProxyInstance(
        DAGOpenCLRendererBuilderTreeTest.class.getClassLoader(), new Class<?>[] {com.hellblazer.luciferase.esvo.dag.DAGOctreeData.class},
        (proxy, method, args) -> {
            if (method.getName().equals("getChildPointers")) {
                return pointers;
            }
            try {
                return method.invoke(dag, args);
            } catch (java.lang.reflect.InvocationTargetException e) {
                throw e.getCause();
            }
        });
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true", disabledReason = "needs an OpenCL device; set RUN_GPU_TESTS=true")
    void aDagTheKernelCannotWalkIsRefusedAtUpload() throws Exception {
        if (!DAGOpenCLRenderer.isOpenCLAvailable()) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "no OpenCL device");
        }
        var good = DAGBuilder.from(tree(ContourFixtures.block(8, 24, 8, 24, 8, 24), 5)).build();
        try (var renderer = new DAGOpenCLRenderer(SIZE, SIZE)) {
            renderer.initialize();
            renderer.uploadData(good);
            var deep = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                                                                     () -> renderer.uploadData(DAGBuilder.from(chain(24)).build()));
            assertTrue(deep.getMessage().contains("24 levels"), deep.getMessage());
            var table = good.getChildPointers().clone();
            table[1] = good.nodeCount() + 3;
            var edge = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                                                                     () -> renderer.uploadData(withPointers(good, table)));
            assertTrue(edge.getMessage().contains("leads to node"), edge.getMessage());
        }
    }

    /**
     * The kernel reads nothing outside the child-pointer table or the node pool: a child that is no node and an entry the
     * table lacks flag the ray (distance -3) and show no hit. The host refuses such a DAG, so the test reaches the upload
     * below the check.
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true", disabledReason = "needs an OpenCL device; set RUN_GPU_TESTS=true")
    void theKernelFlagsAnIndexTheDagDoesNotHave() throws Exception {
        if (!DAGOpenCLRenderer.isOpenCLAvailable()) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "no OpenCL device");
        }
        var good = DAGBuilder.from(tree(ContourFixtures.block(8, 24, 8, 24, 8, 24), 5)).build();
        var outside = good.getChildPointers().clone();
        java.util.Arrays.fill(outside, good.nodeCount() + 9);                       // every child is a node the DAG does not have
        var upload = DAGOpenCLRenderer.class.getDeclaredMethod("uploadDataBuffers", com.hellblazer.luciferase.esvo.dag.DAGOctreeData.class);
        upload.setAccessible(true);
        for (var dag : java.util.List.of(withPointers(good, outside), withPointers(good, new int[0]))) {
            try (var renderer = new DAGOpenCLRenderer(32, 32)) {
                renderer.initialize();
                upload.invoke(renderer, dag);
                renderer.renderFrame(new Vector3f(1.25f, 1.15f, 1.05f), new Vector3f(0.5f, 0.5f, 0.5f), 40.0f);
                var results = renderer.getResultBufferForTesting();
                int lit = 0;
                for (int i = 0; i < 32 * 32; i++) {
                    float d = results.get(i * 4 + 3);
                    lit += d >= 0 ? 1 : 0;
                }
                System.out.printf("OPENCL_DAG_PARITY invalid index: invalid rays %d, overflowed %d, lit %d%n", renderer.invalidRays(),
                                  renderer.overflowedRays(), lit);
                assertTrue(renderer.invalidRays() > 100, "the rays that go into the cube are flagged: " + renderer.invalidRays());
                assertEquals(0, renderer.overflowedRays());
                assertEquals(0, lit, "no ray of this DAG reaches a voxel, so none shows a hit");
            }
        }
    }
}
