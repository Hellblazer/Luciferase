package com.hellblazer.luciferase.esvo.performance;

import com.hellblazer.luciferase.esvo.core.ESVOTraversal;
import org.junit.jupiter.api.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Times the ESVO ray cast on the CPU (the reader {@link ESVOTraversal}, one thread) and in the OpenCL kernel, over
 * ray counts and tree depths. A GPU time is reported only after the dispatch's results have been compared with the
 * CPU reader's on a sample of the rays.
 */
@Tag("performance")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class ESVOPerformanceBenchmark {
    private static final Logger log = LoggerFactory.getLogger(ESVOPerformanceBenchmark.class);

    private static final int[] RAY_COUNTS    = {100, 1_000, 10_000, 100_000, 1_000_000};
    private static final int[] OCTREE_DEPTHS = {4, 6, 8};
    private static final int   WARMUP        = 5;
    private static final int   ITERATIONS    = 20;
    /** The CPU casts about this many rays at most per measurement, so a large ray count takes fewer iterations. */
    private static final int   CPU_RAY_BUDGET = 200_000;
    private static final int   SAMPLE         = 1_000;

    private ESVOKernelHarness harness; // null with the GPU disabled or no OpenCL GPU device
    private long              sink;

    @BeforeAll
    void setup() {
        var disabled = ESVOKernelHarness.disabledReason();
        if (disabled != null) {
            log.warn("{}: CPU times only", disabled);
        } else if (ESVOKernelHarness.deviceAvailable()) {
            harness = new ESVOKernelHarness(); // a device that does not work fails the benchmark
        } else {
            log.warn("No OpenCL GPU device: CPU times only");
        }
    }

    @AfterAll
    void cleanup() {
        if (harness != null) {
            harness.close();
        }
    }

    @Test
    @DisplayName("Benchmark ray traversal performance")
    void benchmarkRayTraversal() {
        for (int depth : OCTREE_DEPTHS) {
            var data = ESVOKernelHarness.tree(depth);
            var tree = ESVOTraversal.Tree.of(data);
            for (int rayCount : RAY_COUNTS) {
                var rays = ESVOKernelHarness.rays(rayCount);
                double cpu = cpuMillis(tree, rays);
                if (harness == null) {
                    log.info("depth {} ({} nodes), {} rays: CPU {} ms", depth, data.getNodeCount(), rayCount,
                             String.format("%.3f", cpu));
                    continue;
                }
                harness.load(data, rays);
                for (int i = 0; i < WARMUP; i++) {
                    harness.dispatch();
                }
                long total = 0;
                for (int i = 0; i < ITERATIONS; i++) {
                    total += harness.dispatch();
                }
                double gpu = total / (double) ITERATIONS / 1e6;
                var parity = harness.verify(tree, rays, SAMPLE); // throws before any GPU time is reported
                log.info("depth {} ({} nodes), {} rays: CPU {} ms, GPU {} ms, CPU/GPU {}; {} rays checked, {} hit",
                         depth, data.getNodeCount(), rayCount, String.format("%.3f", cpu), String.format("%.3f", gpu),
                         String.format("%.2f", cpu / gpu), parity.sampled(), parity.hits());
            }
        }
    }

    /** Mean milliseconds to cast every ray once with the CPU reader. */
    private double cpuMillis(ESVOTraversal.Tree tree, float[] rays) {
        int count = rays.length / ESVOKernelHarness.RAY_STRIDE;
        int iterations = Math.max(1, Math.min(ITERATIONS, CPU_RAY_BUDGET / count));
        for (int i = 0; i < Math.min(WARMUP, iterations - 1); i++) {
            castAll(tree, rays, count);
        }
        long start = System.nanoTime();
        for (int i = 0; i < iterations; i++) {
            castAll(tree, rays, count);
        }
        return (System.nanoTime() - start) / (double) iterations / 1e6;
    }

    private void castAll(ESVOTraversal.Tree tree, float[] rays, int count) {
        for (int i = 0; i < count; i++) {
            sink += ESVOKernelHarness.cast(rays, i, tree).hit ? 1 : 0;
        }
    }
}
