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
                    if (readerHits - agreed > Math.max(8, (int) Math.ceil(0.001 * readerHits)) || kernelOnly > Math.max(8, (int) Math.ceil(0.001 * readerHits))) {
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
}
