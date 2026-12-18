/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 * Part of Luciferase Simulation Framework. Licensed under AGPL v3.0.
 */

package com.hellblazer.luciferase.simulation.examples;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration test for TwoNodeExample - validates distributed volumetric animation.
 *
 * <p>Test Scenario:
 * <ul>
 *   <li>Spawn 2 JVMs (Node1, Node2) with separate bubbles
 *   <li>Node1 bounds: (0-50, 0-50, 0-50), spawns 50 entities
 *   <li>Node2 bounds: (50-100, 0-50, 0-50), receives entities
 *   <li>Entities migrate across x=50 boundary via gRPC
 *   <li>Verify: no entity duplication or loss
 * </ul>
 *
 * <p>Pattern: Reuses ProcessBuilder pattern from ProcessBuilderSpikeTest.
 *
 * <p>Every deadline below is a hang guard, not a speed bound: nothing asserts how fast the nodes run, and
 * each phase fails with the node logs dumped when its ceiling passes. The ceilings sum to less than the
 * {@code @Timeout}, so a stalled phase is reported by its own assertion and not by a bare JUnit timeout.
 * The nodes are started with {@code -Dtwonode.exitOnStdinEof=true}, so they exit when this JVM dies and
 * the pipes close (TwoNodeExampleStdinEofTest covers that).
 *
 * <p>The node logs are deleted when the test ends. To keep them, pass {@code -Dtwonode.logdir=DIR} to the
 * Maven command (surefire hands user properties to the forked test JVM, for example
 * {@code ./mvnw test -pl simulation -Dtest=TwoNodeExampleTest -Dtwonode.logdir=/tmp/twonode}); each log is
 * copied to DIR before it is deleted.
 *
 * @author hal.hildebrand
 */
@Tag("integration")
public class TwoNodeExampleTest {

    /** Ceiling on how long in-flight departures get to arrive after both nodes are frozen. */
    private static final Duration SETTLE_TIMEOUT = Duration.ofSeconds(30);

    /** Ceiling on both nodes starting and printing READY. */
    private static final Duration READY_TIMEOUT = Duration.ofSeconds(60);

    /** Ceiling on Node1 spawning its entities after READY. */
    private static final Duration SPAWN_TIMEOUT = Duration.ofSeconds(30);

    /** Ceiling on the first entity arriving at Node2. */
    private static final Duration FIRST_ARRIVAL_TIMEOUT = Duration.ofSeconds(60);

    /** Ceiling on a node printing FROZEN after FREEZE. */
    private static final Duration FREEZE_TIMEOUT = Duration.ofSeconds(30);

    /** Ceiling on a node answering one REPORT. */
    private static final Duration REPORT_TIMEOUT = Duration.ofSeconds(30);

    /** Departures each node must have dispatched before the freeze, so entities have crossed x=50 both ways. */
    private static final int MIN_DEPARTURES_PER_NODE = 3;

    /** Ceiling on how long the nodes get to reach {@link #MIN_DEPARTURES_PER_NODE}. */
    private static final Duration MIGRATION_TIMEOUT = Duration.ofSeconds(60);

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

        // Clean up log files. With -Dtwonode.logdir=DIR (passed to the forked test JVM by surefire) the
        // node logs are copied there first, so a run on another host can be inspected afterwards.
        var keepDir = System.getProperty("twonode.logdir");
        for (var logFile : logFiles) {
            try {
                if (keepDir != null && Files.exists(logFile)) {
                    Files.createDirectories(Path.of(keepDir));
                    Files.copy(logFile, Path.of(keepDir).resolve(logFile.getFileName()),
                               java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
                Files.deleteIfExists(logFile);
            } catch (IOException e) {
                // Ignore cleanup errors
            }
        }
        logFiles.clear();
    }

    @Test
    @Timeout(value = 600, unit = TimeUnit.SECONDS)
    void testTwoNodeEntityMigration() throws Exception {
        // Setup: Dynamic ports for gRPC servers
        var node1Port = findAvailablePort();
        var node2Port = findAvailablePort();

        System.out.println("Starting TwoNodeExample test:");
        System.out.println("  Node 1: port " + node1Port + " (bounds: 0-50)");
        System.out.println("  Node 2: port " + node2Port + " (bounds: 50-100)");

        // Start Node 1 (will spawn entities)
        var node1 = startNodeProcess("Node1", node1Port, node2Port);
        processes.add(node1);

        // Start Node 2 (will receive entities)
        var node2 = startNodeProcess("Node2", node2Port, node1Port);
        processes.add(node2);

        // Phase 1: Wait for both nodes to be ready
        assertThat(waitForNodesReady(node1, node2, READY_TIMEOUT))
            .as("Both nodes should start and be ready within %s", READY_TIMEOUT)
            .isTrue();
        System.out.println("✓ Both nodes ready");

        // Phase 2: Wait for entities to spawn in Node 1
        assertThat(pollForMarker(0, "ENTITIES_SPAWNED", SPAWN_TIMEOUT))
            .as("Node 1 should spawn entities within %s", SPAWN_TIMEOUT)
            .isTrue();
        System.out.println("✓ Entities spawned in Node 1");

        // Phase 3: Wait for at least one entity to migrate to Node 2
        // (Entities move randomly, some should cross the x=50 boundary)
        assertThat(pollForMarker(1, "ENTITY_ARRIVED", FIRST_ARRIVAL_TIMEOUT))
            .as("At least one entity should migrate from Node 1 to Node 2")
            .isTrue();
        System.out.println("✓ Entity migration detected");

        // Phase 4: Wait until entities have crossed the boundary in both directions several times, so the
        // accounting below covers many migrations and not only the first arrival.
        assertThat(pollForMigrations(node1, node2, MIN_DEPARTURES_PER_NODE, MIGRATION_TIMEOUT))
            .as("Each node should dispatch at least %d departures within %s", MIN_DEPARTURES_PER_NODE,
                MIGRATION_TIMEOUT)
            .isTrue();
        System.out.println("✓ Entities migrated in both directions");

        // Phase 5: Verify no entity duplication or loss
        // Freeze both nodes, then both counts must sum to the 50 spawned entities
        verifyEntityAccountingConsistent(node1, node2);
        System.out.println("✓ Entity accounting consistent");

        System.out.println("✓ TwoNodeExample test PASSED");
    }

    /**
     * Start a node process for TwoNodeExample.
     *
     * @param nodeName Node name ("Node1" or "Node2")
     * @param serverPort Port this node listens on
     * @param peerPort Port of peer node
     * @return Started Process
     */
    private Process startNodeProcess(String nodeName, int serverPort, int peerPort) throws IOException {
        var javaHome = System.getProperty("java.home");
        var classPath = System.getProperty("java.class.path");
        var logFile = Files.createTempFile("two-node-" + nodeName.toLowerCase() + "-", ".log");
        logFiles.add(logFile);

        var pb = new ProcessBuilder(
            javaHome + "/bin/java",
            "-Dtwonode.exitOnStdinEof=true",
            "-cp", classPath,
            "com.hellblazer.luciferase.simulation.examples.TwoNodeExample",
            nodeName,
            String.valueOf(serverPort),
            String.valueOf(peerPort)
        );

        pb.redirectErrorStream(true);
        pb.redirectOutput(logFile.toFile());

        var process = pb.start();
        System.out.println("Started " + nodeName + " (PID: " + process.pid() + ", log: " + logFile + ")");
        return process;
    }

    /**
     * Wait for both nodes to report "READY" in their output.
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
                return true;
            }

            Thread.sleep(100);
        }

        System.err.println("Timeout waiting for nodes to be ready");
        dumpProcessLogs(node1, node2);
        return false;
    }

    /**
     * Poll for a specific marker in a log file.
     */
    private boolean pollForMarker(int logIndex, String marker, Duration timeout) throws Exception {
        var deadline = System.currentTimeMillis() + timeout.toMillis();

        while (System.currentTimeMillis() < deadline) {
            // Check if process is still alive
            if (logIndex < processes.size() && !processes.get(logIndex).isAlive()) {
                System.err.println("ERROR: Process " + logIndex + " terminated unexpectedly");
                dumpProcessLogs(processes.get(logIndex));
                return false;
            }

            if (checkLogForMarker(logIndex, marker)) {
                return true;
            }

            Thread.sleep(200);
        }

        System.err.println("Timeout waiting for marker: " + marker);
        dumpProcessLogs(processes.get(logIndex));
        return false;
    }

    /**
     * Check if log file contains a specific marker.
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
     * Poll REPORT on both nodes until each has dispatched at least {@code minDepartures} departures.
     * Returns false when the deadline passes first.
     */
    private boolean pollForMigrations(Process node1, Process node2, int minDepartures, Duration timeout)
    throws Exception {
        var deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            var r1 = report(0, node1);
            var r2 = report(1, node2);
            if (r1.sent() >= minDepartures && r2.sent() >= minDepartures) {
                System.out.println("  Departures before freeze: Node 1 " + r1 + ", Node 2 " + r2);
                return true;
            }
            if (System.nanoTime() > deadline) {
                System.err.println("Timeout waiting for departures: Node 1 " + r1 + ", Node 2 " + r2);
                dumpProcessLogs(node1, node2);
                return false;
            }
            Thread.sleep(200);
        }
    }

    /** One REPORT reply: entities in the bubble, departures dispatched, arrivals added. */
    private record Report(int count, int sent, int received) { }

    private static final java.util.regex.Pattern REPORT_LINE = java.util.regex.Pattern.compile(
        "FINAL_COUNT:\\s+(\\d+)\\s+SENT:\\s+(\\d+)\\s+RECEIVED:\\s+(\\d+)");

    /**
     * Verify entity accounting is consistent across both nodes: no entity duplicated or lost.
     *
     * <p>The nodes keep migrating entities across x=50 several times a second and log ENTITY_COUNT on
     * their own 500 ms schedules, so the last count of one node and the last count of the other are taken
     * at different instants and rarely sum to the spawn count. Instead, freeze both nodes (no further
     * departures) and wait for FROZEN from each. FROZEN does not mean settled: a departure is an async RPC
     * that returns once dispatched, and the peer adds the entity later on its own executor. Each node
     * therefore reports the departures it sent and the arrivals it added, and the population is settled
     * when each node's SENT equals the peer's RECEIVED. Only then must the two counts sum to the 50
     * entities Node1 spawned. If the counters do not close within the settle deadline, an entity was lost
     * (sent more than the peer received) or duplicated (received more than the peer sent).
     */
    private void verifyEntityAccountingConsistent(Process node1, Process node2) throws Exception {
        var expectedCount = 50; // Node1 spawns 50 entities

        sendCommand(node1, "FREEZE");
        sendCommand(node2, "FREEZE");
        assertThat(pollForMarker(0, "FROZEN", FREEZE_TIMEOUT))
            .as("Node 1 should stop migrating after FREEZE").isTrue();
        assertThat(pollForMarker(1, "FROZEN", FREEZE_TIMEOUT))
            .as("Node 2 should stop migrating after FREEZE").isTrue();

        // Poll REPORT until the in-flight departures have all been received, or the settle deadline passes.
        var settleDeadline = System.nanoTime() + SETTLE_TIMEOUT.toNanos();
        Report r1;
        Report r2;
        boolean settled;
        do {
            r1 = report(0, node1);
            r2 = report(1, node2);
            settled = r1.sent() == r2.received() && r2.sent() == r1.received();
            if (!settled) {
                Thread.sleep(100);
            }
        } while (!settled && System.nanoTime() < settleDeadline);

        var totalCount = r1.count() + r2.count();
        System.out.println("Entity distribution after freeze (settled=" + settled + "):");
        System.out.println("  Node 1: " + r1);
        System.out.println("  Node 2: " + r2);
        System.out.println("  Total:  " + totalCount + " (expected: " + expectedCount + ")");

        if (!settled || totalCount != expectedCount) {
            dumpProcessLogs(node1, node2);
        }
        var lost = Math.max(0, r1.sent() - r2.received()) + Math.max(0, r2.sent() - r1.received());
        var duplicated = Math.max(0, r2.received() - r1.sent()) + Math.max(0, r1.received() - r2.sent());
        assertThat(settled)
            .as("Departures should all be received within %s of the freeze: lost=%d (sent more than the peer "
                + "received), duplicated=%d (received more than the peer sent); Node1 %s, Node2 %s",
                SETTLE_TIMEOUT, lost, duplicated, r1, r2)
            .isTrue();
        assertThat(totalCount)
            .as("Entity accounting should be consistent (no duplication or loss): Node1 %s + Node2 %s",
                r1, r2)
            .isEqualTo(expectedCount);
    }

    /**
     * Send REPORT to one node and return its reply. Waits for a new FINAL_COUNT line, since earlier
     * REPORT replies stay in the log.
     */
    private Report report(int logIndex, Process node) throws Exception {
        var before = countLines(logIndex, "FINAL_COUNT:");
        sendCommand(node, "REPORT");
        var deadline = System.nanoTime() + REPORT_TIMEOUT.toNanos();
        while (countLines(logIndex, "FINAL_COUNT:") <= before) {
            if (System.nanoTime() > deadline || !node.isAlive()) {
                dumpProcessLogs(node);
                throw new AssertionError("Node " + (logIndex + 1) + " did not answer REPORT");
            }
            Thread.sleep(20);
        }
        var lines = Files.readAllLines(logFiles.get(logIndex));
        for (int i = lines.size() - 1; i >= 0; i--) {
            var m = REPORT_LINE.matcher(lines.get(i));
            if (m.find()) {
                return new Report(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)),
                                  Integer.parseInt(m.group(3)));
            }
        }
        dumpProcessLogs(node);
        throw new AssertionError("Node " + (logIndex + 1) + " REPORT line did not parse");
    }

    private long countLines(int logIndex, String marker) throws IOException {
        var logFile = logFiles.get(logIndex);
        if (!Files.exists(logFile)) {
            return 0;
        }
        try (var lines = Files.lines(logFile)) {
            return lines.filter(l -> l.contains(marker)).count();
        }
    }

    /**
     * Send one control line to a node's stdin.
     */
    private void sendCommand(Process node, String command) throws IOException {
        if (!node.isAlive()) {
            dumpProcessLogs(node);
            throw new AssertionError("Node " + (processes.indexOf(node) + 1) + " exited before " + command
                                     + " (exit value " + node.exitValue() + ")");
        }
        try {
            var out = node.getOutputStream();
            out.write((command + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            out.flush();
        } catch (IOException e) {
            dumpProcessLogs(node);
            throw new AssertionError("Node " + (processes.indexOf(node) + 1) + " did not accept " + command
                                     + ": " + e.getMessage(), e);
        }
    }

    /**
     * Dump the log of each given process (the log at the same index as the process in {@code processes}).
     */
    private void dumpProcessLogs(Process... toDump) throws IOException {
        for (var process : toDump) {
            var index = processes.indexOf(process);
            System.err.println("\n=== Log for node " + (index + 1) + " ===");
            if (index < 0 || index >= logFiles.size()) {
                System.err.println("No log registered for this process");
                continue;
            }
            var logFile = logFiles.get(index);
            if (Files.exists(logFile)) {
                Files.readAllLines(logFile).forEach(System.err::println);
            } else {
                System.err.println("Log file does not exist: " + logFile);
            }
        }
    }

    /**
     * Find an available port for binding.
     */
    private int findAvailablePort() {
        try (var socket = new ServerSocket(0)) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new RuntimeException("Failed to find available port", e);
        }
    }
}
