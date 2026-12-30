package com.hellblazer.luciferase.esvo.performance;

import com.hellblazer.luciferase.esvo.core.ESVOOctreeData;
import com.hellblazer.luciferase.esvo.core.ESVOTraversal;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.RunnerException;
import org.openjdk.jmh.runner.options.Options;
import org.openjdk.jmh.runner.options.OptionsBuilder;
import org.slf4j.LoggerFactory;

import java.util.concurrent.TimeUnit;

/**
 * JMH microbenchmarks of the ESVO ray cast on the CPU (the reader {@link ESVOTraversal}) and in the OpenCL kernel.
 * The GPU benchmark fails, and so reports no time, without an OpenCL GPU device or when the kernel's results do not
 * agree with the CPU reader's on a sample of the rays.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Fork(value = 2, jvmArgs = {"-Xms2G", "-Xmx2G", "--enable-native-access=ALL-UNNAMED"})
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
public class ESVOJMHBenchmark {

    private static final int SAMPLE = 1_000;

    /** The tree and the rays cast through it. */
    @State(Scope.Benchmark)
    public static class Scene {
        @Param({"100", "1000", "10000"})
        public int rayCount;

        @Param({"4", "6", "8"})
        public int octreeDepth;

        ESVOOctreeData     data;
        ESVOTraversal.Tree tree;
        float[]            rays;

        @Setup(Level.Trial)
        public void setup() {
            data = ESVOKernelHarness.tree(octreeDepth);
            tree = ESVOTraversal.Tree.of(data);
            rays = ESVOKernelHarness.rays(rayCount);
        }
    }

    /** The kernel with the scene loaded. */
    @State(Scope.Benchmark)
    public static class Device {
        private ESVOKernelHarness harness;

        @Setup(Level.Trial)
        public void setup(Scene scene) {
            harness = new ESVOKernelHarness();
            harness.load(scene.data, scene.rays);
            harness.dispatch();
            harness.verify(scene.tree, scene.rays, SAMPLE);
        }

        /** The results the timed dispatches left must still be the reader's. */
        @TearDown(Level.Iteration)
        public void check(Scene scene) {
            harness.verify(scene.tree, scene.rays, SAMPLE);
        }

        @TearDown(Level.Trial)
        public void close() {
            harness.close();
        }
    }

    @Benchmark
    public int benchmarkCPUTraversal(Scene scene) {
        int hits = 0;
        for (int i = 0; i < scene.rayCount; i++) {
            hits += ESVOKernelHarness.cast(scene.rays, i, scene.tree).hit ? 1 : 0;
        }
        return hits;
    }

    @Benchmark
    public long benchmarkGPUTraversal(Device device) {
        return device.harness.dispatch();
    }

    public static void main(String[] args) throws RunnerException {
        var included = ESVOJMHBenchmark.class.getSimpleName();
        var disabled = ESVOKernelHarness.disabledReason();
        if (disabled != null) {
            LoggerFactory.getLogger(ESVOJMHBenchmark.class).warn("{}: CPU benchmark only", disabled);
            included += ".benchmarkCPUTraversal";
        }

        Options opt = new OptionsBuilder()
            .include(included)
            .forks(2)
            .shouldFailOnError(true)
            .build();

        new Runner(opt).run();
    }
}
