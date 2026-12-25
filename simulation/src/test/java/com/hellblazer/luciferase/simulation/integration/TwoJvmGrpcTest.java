/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 * Part of Luciferase Simulation Framework. Licensed under AGPL v3.0.
 */

package com.hellblazer.luciferase.simulation.integration;

import com.hellblazer.luciferase.simulation.ChildPorts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Two-JVM test of the ProcessBuilder multi-JVM testing pattern: ProcessBuilder spawns 2 JVMs
 * (see {@link NodeProcess}) that communicate via GrpcBubbleNetworkChannel. It started as a spike
 * (Luciferase-8znoq.59 moved it out of the former {@code spike} package) and is the cross-JVM gRPC
 * test that ci-batch-2 runs.
 *
 * @author hal.hildebrand
 */
@Tag("integration")
public class TwoJvmGrpcTest {

    private final List<Process> processes = new ArrayList<>();
    private final List<Path> logFiles = new ArrayList<>();

    @AfterEach
    void cleanup() throws Exception {
        // Destroy all spawned processes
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

        // Clean up log files
        for (var logFile : logFiles) {
            try {
                Files.deleteIfExists(logFile);
            } catch (IOException e) {
                // Ignore cleanup errors
            }
        }
        logFiles.clear();
    }

    @Test
    // The run is four waits of up to 60 s each (each child's port, READY, the event). This is longer than all of them
    // together, so a slow run fails in the wait it has reached, which says what it was waiting for
    @Timeout(value = 270, unit = TimeUnit.SECONDS)
    void testTwoProcessCommunication() throws Exception {
        var node1Id = UUID.randomUUID();
        var node2Id = UUID.randomUUID();
        var testEntityId = UUID.randomUUID();

        System.out.println("Starting two-process gRPC test:");
        System.out.println("  Node 1: " + node1Id);
        System.out.println("  Node 2: " + node2Id);
        System.out.println("  Test Entity: " + testEntityId);

        // Start Node 1 (will receive event from Node 2)
        var node1 = startNodeProcess("Node1", node1Id, node2Id);
        processes.add(node1);

        // Start Node 2 (will send event to Node 1)
        var node2 = startNodeProcess("Node2", node2Id, node1Id);
        processes.add(node2);

        // Each binds a port of its own and learns the other's
        ChildPorts.introduce(node1, logFiles.get(0), node2, logFiles.get(1), Duration.ofSeconds(60));

        // Wait for both nodes to be ready (check log output). The limit is a ceiling, not a delay: the
        // two JVMs took 6.6 s to report READY on a loaded GitHub runner, so it is generous.
        assertThat(waitForNodesReady(node1, node2, Duration.ofSeconds(60)))
            .as("Both nodes should start and be ready")
            .isTrue();

        // Node 2 sends EntityDepartureEvent to Node 1
        // This happens automatically in NodeProcess after initialization
        System.out.println("Waiting for entity departure event to be received...");

        // Poll Node 1 output for event reception confirmation
        var eventReceived = pollForEvent(node1, Duration.ofSeconds(60));
        assertThat(eventReceived)
            .as("Node 1 should receive EntityDepartureEvent from Node 2")
            .isTrue();

        System.out.println("Two JVMs communicated via gRPC");
    }

    /**
     * Start a node process with gRPC server.
     *
     * @param name Node name for logging
     * @param nodeId UUID for this node
     * @param remoteNodeId UUID of remote node
     * @return Started Process
     */
    private Process startNodeProcess(String name, UUID nodeId, UUID remoteNodeId) throws IOException {
        var javaHome = System.getProperty("java.home");
        var classPath = System.getProperty("java.class.path");
        var logFile = Files.createTempFile("node-" + name + "-", ".log");
        logFiles.add(logFile);

        var pb = new ProcessBuilder(
            javaHome + "/bin/java",
            "-cp", classPath,
            "com.hellblazer.luciferase.simulation.integration.NodeProcess",
            name,
            nodeId.toString(),
            "0",
            remoteNodeId.toString(),
            "0"
        );

        pb.redirectErrorStream(true);
        pb.redirectOutput(logFile.toFile());

        var process = pb.start();
        System.out.println("Started " + name + " (PID: " + process.pid() + ", log: " + logFile + ")");
        return process;
    }

    /**
     * Wait for both nodes to report "READY" in their output.
     *
     * @param node1 First process
     * @param node2 Second process
     * @param timeout Maximum time to wait
     * @return true if both nodes ready, false on timeout
     */
    private boolean waitForNodesReady(Process node1, Process node2, Duration timeout) throws Exception {
        var deadline = System.currentTimeMillis() + timeout.toMillis();
        var node1Ready = false;
        var node2Ready = false;

        while (System.currentTimeMillis() < deadline) {
            // Check if processes are still alive
            if (!node1.isAlive() || !node2.isAlive()) {
                System.err.println("ERROR: One or both nodes terminated unexpectedly");
                dumpProcessLogs(node1, node2);
                return false;
            }

            // Check log files for READY markers
            if (!node1Ready) {
                node1Ready = checkLogForMarker(0, "READY");
            }
            if (!node2Ready) {
                node2Ready = checkLogForMarker(1, "READY");
            }

            if (node1Ready && node2Ready) {
                System.out.println("Both nodes are READY");
                return true;
            }

            Thread.sleep(100);
        }

        System.err.println("Timeout waiting for nodes to be ready");
        dumpProcessLogs(node1, node2);
        return false;
    }

    /**
     * Poll Node 1 output for event reception confirmation.
     *
     * @param node1 Process to poll
     * @param timeout Maximum time to wait
     * @return true if event received, false on timeout
     */
    private boolean pollForEvent(Process node1, Duration timeout) throws Exception {
        var deadline = System.currentTimeMillis() + timeout.toMillis();

        while (System.currentTimeMillis() < deadline) {
            if (!node1.isAlive()) {
                System.err.println("ERROR: Node 1 terminated unexpectedly");
                dumpProcessLogs(node1);
                return false;
            }

            // Check for event reception marker in log
            if (checkLogForMarker(0, "EVENT_RECEIVED")) {
                return true;
            }

            Thread.sleep(100);
        }

        System.err.println("Timeout waiting for event reception");
        dumpProcessLogs(node1);
        return false;
    }

    /**
     * Check if log file contains a specific marker.
     *
     * @param logIndex Index into logFiles list
     * @param marker Marker string to search for
     * @return true if marker found
     */
    private boolean checkLogForMarker(int logIndex, String marker) throws IOException {
        var logFile = logFiles.get(logIndex);
        if (!Files.exists(logFile)) {
            return false;
        }

        var lines = Files.readAllLines(logFile);
        return lines.stream().anyMatch(line -> line.contains(marker));
    }

    /**
     * Dump process logs for debugging.
     */
    private void dumpProcessLogs(Process... processes) throws IOException {
        for (int i = 0; i < processes.length; i++) {
            if (i < logFiles.size()) {
                var logFile = logFiles.get(i);
                System.err.println("\n=== Log for process " + (i + 1) + " ===");
                if (Files.exists(logFile)) {
                    Files.readAllLines(logFile).forEach(System.err::println);
                } else {
                    System.err.println("Log file does not exist: " + logFile);
                }
            }
        }
    }
}
