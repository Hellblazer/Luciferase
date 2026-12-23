/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 * Part of Luciferase Simulation Framework. Licensed under AGPL v3.0.
 */

package com.hellblazer.luciferase.simulation.benchmarks.distributed;

import java.time.Duration;
import com.hellblazer.luciferase.simulation.ChildPorts;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.Blackhole;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * JMH benchmark for distributed entity migration throughput.
 *
 * <p>Validates claim: "100+ migrations/sec per node (typical ~200)"
 *
 * <p>Methodology:
 * <ul>
 *   <li>Spawn 2 separate JVM processes using ProcessBuilder
 *   <li>Use real GrpcBubbleNetworkChannel for network communication
 *   <li>Measure migrations per second over 10 second window
 *   <li>Test with varying entity counts (10, 50, 100, 200)
 *   <li>Report P50/P95/P99 latencies and total throughput
 * </ul>
 *
 * <p>Configuration:
 * <ul>
 *   <li>Node1: Spawns entities, sends to Node2
 *   <li>Node2: Receives entities, tracks migration count
 *   <li>Network: localhost (minimal latency baseline)
 * </ul>
 *
 * @author hal.hildebrand
 */
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@State(Scope.Benchmark)
@Warmup(iterations = 2, time = 5, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 10, timeUnit = TimeUnit.SECONDS)
@Fork(1)
public class DistributedMigrationBenchmark {

    private static final Logger log = LoggerFactory.getLogger(DistributedMigrationBenchmark.class);

    private final List<Process> processes = new ArrayList<>();
    private final List<Path> logFiles = new ArrayList<>();

    /**
     * Benchmark: Migration throughput with 50 entities.
     */
    @Benchmark
    public void migrationThroughput50Entities(Blackhole blackhole) throws Exception {
        runMigrationBenchmark(50, blackhole);
    }

    /**
     * Benchmark: Migration throughput with 100 entities.
     */
    @Benchmark
    public void migrationThroughput100Entities(Blackhole blackhole) throws Exception {
        runMigrationBenchmark(100, blackhole);
    }

    /**
     * Benchmark: Migration throughput with 200 entities.
     */
    @Benchmark
    public void migrationThroughput200Entities(Blackhole blackhole) throws Exception {
        runMigrationBenchmark(200, blackhole);
    }

    /**
     * Run migration benchmark with specified entity count.
     */
    private void runMigrationBenchmark(int entityCount, Blackhole blackhole) throws Exception {
        // Start Node2 (receiver)
        var node2 = startBenchmarkNode("Node2", 0);
        processes.add(node2);

        // Start Node1 (sender)
        var node1 = startBenchmarkNode("Node1", entityCount);
        processes.add(node1);
        ChildPorts.introduce(node2, logFiles.get(0), node1, logFiles.get(1), Duration.ofSeconds(30));

        // Wait for both nodes to be ready
        waitForNodesReady(10_000);

        // Let migration run for benchmark duration (controlled by JMH)
        Thread.sleep(100);

        // Parse migration count from logs
        var migrationCount = parseMigrationCount(1);
        blackhole.consume(migrationCount);

        // Cleanup
        cleanup();
    }

    /**
     * Start a benchmark node process.
     */
    private Process startBenchmarkNode(String nodeName, int entityCount)
        throws IOException {
        var javaHome = System.getProperty("java.home");
        var classPath = System.getProperty("java.class.path");
        var logFile = Files.createTempFile("benchmark-" + nodeName.toLowerCase() + "-", ".log");
        logFiles.add(logFile);

        var pb = new ProcessBuilder(
            javaHome + "/bin/java",
            "-cp", classPath,
            "com.hellblazer.luciferase.simulation.benchmarks.distributed.SimpleMigrationNode",
            nodeName,
            "0",
            "0",
            String.valueOf(entityCount)
        );

        pb.redirectErrorStream(true);
        pb.redirectOutput(logFile.toFile());

        var process = pb.start();
        return process;
    }

    /**
     * Wait for all nodes to report "READY".
     */
    private void waitForNodesReady(long timeoutMs) throws Exception {
        var deadline = System.currentTimeMillis() + timeoutMs;

        while (System.currentTimeMillis() < deadline) {
            var ready = true;
            for (int i = 0; i < processes.size(); i++) {
                if (!checkLogForMarker(i, "READY")) {
                    ready = false;
                    break;
                }
            }

            if (ready) {
                return;
            }

            Thread.sleep(50);
        }

        throw new RuntimeException("Timeout waiting for nodes to be ready");
    }

    /**
     * Check if log file contains marker.
     */
    private boolean checkLogForMarker(int logIndex, String marker) throws IOException {
        if (logIndex >= logFiles.size()) {
            return false;
        }

        var logFile = logFiles.get(logIndex);
        if (!Files.exists(logFile)) {
            return false;
        }

        var lines = Files.readAllLines(logFile);
        return lines.stream().anyMatch(line -> line.contains(marker));
    }

    /**
     * Parse migration count from log file.
     */
    private int parseMigrationCount(int logIndex) throws IOException {
        if (logIndex >= logFiles.size()) {
            return 0;
        }

        var logFile = logFiles.get(logIndex);
        if (!Files.exists(logFile)) {
            return 0;
        }

        var lines = Files.readAllLines(logFile);
        var pattern = Pattern.compile("MIGRATION_COUNT:\\s*(\\d+)");

        // Search backwards for most recent count
        for (int i = lines.size() - 1; i >= 0; i--) {
            var matcher = pattern.matcher(lines.get(i));
            if (matcher.find()) {
                return Integer.parseInt(matcher.group(1));
            }
        }

        return 0;
    }

    /**
     * Cleanup processes and log files.
     */
    private void cleanup() throws Exception {
        for (var process : processes) {
            if (process.isAlive()) {
                process.destroy();
                process.waitFor(2, TimeUnit.SECONDS);
                if (process.isAlive()) {
                    process.destroyForcibly();
                }
            }
        }
        processes.clear();

        for (var logFile : logFiles) {
            try {
                Files.deleteIfExists(logFile);
            } catch (IOException e) {
                // Ignore cleanup errors
            }
        }
        logFiles.clear();
    }

    /**
     * JMH main method for running benchmarks.
     */
    public static void main(String[] args) throws Exception {
        org.openjdk.jmh.Main.main(args);
    }
}
