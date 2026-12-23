/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 * Part of Luciferase Simulation Framework. Licensed under AGPL v3.0.
 */

package com.hellblazer.luciferase.simulation.integration.multiprocess;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfEnvironmentVariable;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Multi-process integration test for crash detection and recovery.
 *
 * <p>Validates:
 * <ul>
 *   <li>Detection when peer process crashes unexpectedly
 *   <li>Graceful degradation when peer unavailable
 *   <li>Recovery when crashed peer restarts
 *   <li>Entity redistribution after crash
 * </ul>
 *
 * <p>Difference from NetworkPartitionTest:
 * - NetworkPartitionTest: Controlled shutdown (destroy())
 * - ProcessCrashTest: Unexpected termination (destroyForcibly())
 *
 * @author hal.hildebrand
 */
@Tag("integration")
@DisabledIfEnvironmentVariable(named = "CI", matches = "true",
    disabledReason = "Multi-process integration test: spawns child JVMs and forces crashes; CI scheduling makes timing assertions non-deterministic. See simulation/doc/DISABLED_TESTS_POLICY.md.")
public class ProcessCrashTest {

    /** A hang guard, not a performance bound: how long to wait for a child JVM to say something. */
    private static final Duration HANG_GUARD = Duration.ofSeconds(60);

    /** The process in each slot and the log it writes. A restart replaces both, so a poll reads the live process. */
    private final List<Process> processes = new ArrayList<>();
    private final List<Path>    logFiles  = new ArrayList<>();
    private final List<Path>    allLogs   = new ArrayList<>();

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
        for (var logFile : allLogs) {
            try {
                Files.deleteIfExists(logFile);
            } catch (IOException e) {
                // Ignore cleanup errors
            }
        }
        logFiles.clear();
        allLogs.clear();
    }

    /**
     * Test crash during normal operation.
     *
     * Phase 1: Both nodes running normally
     * Phase 2: Node 2 crashes (forcibly terminated)
     * Phase 3: Node 1 continues operating
     * Phase 4: Node 2 restarts and Node 1 reaches it again
     *
     * <p>Nothing carries Node 2's entities across a crash: the total over both nodes is short by exactly what Node 2
     * held when it died. Everything else is kept, including an entity Node 1 sends to the dead peer.
     *
     * <p>Node 2's share is what its log says it held, which is exact only if nothing was on the way when it was
     * killed; the test checks that.
     */
    @Test
    // Above 60 s because the run is several child JVM starts and waits in turn, each with its own guard that says what it
    // was waiting for; this only ends a run stuck outside them
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    void testCrashDuringOperation() throws Exception {
        // Setup: Dynamic ports for gRPC servers
        var node1Port = findAvailablePort();
        var node2Port = findAvailablePort();

        System.out.println("=== Process Crash Test ===");
        System.out.println("  Node 1: port " + node1Port + " (10 entities)");
        System.out.println("  Node 2: port " + node2Port + " (10 entities)");
        System.out.println("  Scenario: Node2 crashes forcibly, Node1 continues, Node2 recovers");

        // Phase 1: Start both nodes
        startNodeProcess(0, "Node1", node1Port, node2Port, 10);
        var node2 = startNodeProcess(1, "Node2", node2Port, node1Port, 10);

        // Wait for both nodes to be ready
        assertThat(waitForNodesReady(HANG_GUARD)).as("Both nodes should start and be ready").isTrue();
        System.out.println("✓ Both nodes ready");

        // Wait for entities to spawn
        assertThat(pollForMarker(0, "ENTITIES_SPAWNED", HANG_GUARD)).as("Node 1 should spawn entities").isTrue();
        assertThat(pollForMarker(1, "ENTITIES_SPAWNED", HANG_GUARD)).as("Node 2 should spawn entities").isTrue();
        System.out.println("✓ Entities spawned on both nodes");

        // Run until each node has sent an entity and taken one in, so the crash hits a path that has carried traffic
        for (var node : List.of(0, 1)) {
            assertThat(pollForMarker(node, "ENTITY_MIGRATED:", HANG_GUARD)).as("node %s sends", node).isTrue();
            assertThat(pollForMarker(node, "ENTITY_ARRIVED", HANG_GUARD)).as("node %s receives", node).isTrue();
        }

        // Phase 2: Crash Node 2 (forcibly terminate)
        System.out.println("\n=== Simulating Unexpected Crash ===");
        var crashedLog = logFiles.get(1);
        node2.destroyForcibly();
        assertThat(node2.waitFor(HANG_GUARD.toSeconds(), TimeUnit.SECONDS)).as("Node 2 should die").isTrue();
        System.out.println("✓ Node 2 crashed (exit code: " + node2.exitValue() + ")");
        var lostWithNode2 = NodeLogs.held(crashedLog, 10);

        // Phase 3: Node 1 continues operating: its simulation loop reports again after the crash
        assertThat(NodeLogs.pollForNewMarker(logFiles.get(0), "LAMPORT_CLOCK:", HANG_GUARD))
            .as("Node 1 should keep ticking after its peer crashed")
            .isTrue();
        assertThat(processes.get(0).isAlive()).as("Node 1 should continue running after peer crash").isTrue();
        var log0 = logFiles.get(0);
        var sentBeforeRestart = NodeLogs.sent(log0);
        var arrivedBeforeRestart = NodeLogs.arrived(log0);
        assertThat(sentBeforeRestart).as("nothing in flight at the crash: what Node 1 sent, Node 2 took in")
                                     .isEqualTo(NodeLogs.arrived(crashedLog));
        assertThat(arrivedBeforeRestart).as("nothing in flight at the crash: what Node 2 sent, Node 1 took in")
                                        .isEqualTo(NodeLogs.sent(crashedLog));

        // Phase 4: Restart crashed node. Its log is new, so what follows is read from the restarted process
        System.out.println("\n=== Recovery ===");
        node2 = startNodeProcess(1, "Node2", node2Port, node1Port, 0); // No initial entities
        assertThat(pollForMarker(1, "READY", HANG_GUARD)).as("Node 2 should restart successfully").isTrue();
        System.out.println("✓ Node 2 recovered");

        // The restarted node holds nothing of its own, so anything that arrives there came from Node 1
        assertThat(pollForMarker(1, "ENTITY_ARRIVED", HANG_GUARD))
            .as("Node 1 should reach the restarted Node 2")
            .isTrue();
        assertThat(processes.get(1).isAlive()).as("Node 2 should be running after recovery").isTrue();

        NodeLogs.assertBooksBalance(logFiles.get(0), 10, HANG_GUARD);
        NodeLogs.assertBooksBalance(logFiles.get(1), 0, HANG_GUARD);
        var total = NodeLogs.matchedTotal(log0, sentBeforeRestart, arrivedBeforeRestart, logFiles.get(1), HANG_GUARD);
        assertThat(total + lostWithNode2).as("every entity is on a node, but those Node 2 took down with it")
                                         .isEqualTo(20L);

        // Phase 5: kill Node 2 again and let Node 1 send to the dead peer: it keeps what it could not hand over
        System.out.println("\n=== Sending to a dead peer ===");
        node2.destroyForcibly();
        assertThat(node2.waitFor(HANG_GUARD.toSeconds(), TimeUnit.SECONDS)).as("Node 2 should die").isTrue();
        assertThat(NodeLogs.pollForNewMarker(log0, "ENTITY_COUNT:", HANG_GUARD)).isTrue();
        var heldBefore = NodeLogs.lastEntityCount(log0);
        var sentBefore = NodeLogs.sent(log0);

        assertThat(NodeLogs.pollForNewMarker(log0, "MIGRATION_FAILED:", HANG_GUARD))
            .as("Node 1 should try to send to the dead peer")
            .isTrue();
        NodeLogs.assertBooksBalance(log0, 10, HANG_GUARD);
        assertThat(NodeLogs.sent(log0)).as("nothing is handed to a dead peer").isEqualTo(sentBefore);
        assertThat(NodeLogs.lastEntityCount(log0)).as("Node 1 keeps every entity").isEqualTo(heldBefore);

        System.out.println("✓ Process Crash Test PASSED");
    }

    /**
     * Test rapid crash and recovery cycles.
     */
    @Test
    // Above 60 s because the run is several child JVM starts and waits in turn, each with its own guard that says what it
    // was waiting for; this only ends a run stuck outside them
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    void testRapidCrashRecovery() throws Exception {
        // Setup: Dynamic ports for gRPC servers
        var node1Port = findAvailablePort();
        var node2Port = findAvailablePort();

        System.out.println("=== Rapid Crash/Recovery Test ===");
        System.out.println("  Node 1: port " + node1Port + " (stable)");
        System.out.println("  Node 2: port " + node2Port + " (crashes 3 times)");
        System.out.println("  Scenario: Node2 crashes and recovers repeatedly");

        // Start Node 1 (stable)
        startNodeProcess(0, "Node1", node1Port, node2Port, 15);

        // Wait for Node 1 to be ready
        assertThat(pollForMarker(0, "READY", HANG_GUARD)).as("Node 1 should start").isTrue();
        System.out.println("✓ Node 1 ready");

        // Crash/recovery cycle 3 times
        for (int cycle = 1; cycle <= 3; cycle++) {
            System.out.println("\n=== Crash/Recovery Cycle " + cycle + " ===");

            // Start Node 2 and wait for this process, not an earlier one, to report ready
            var node2 = startNodeProcess(1, "Node2", node2Port, node1Port, 0);
            assertThat(pollForMarker(1, "READY", HANG_GUARD)).as("Node 2 should start in cycle " + cycle).isTrue();
            System.out.println("  ✓ Node 2 started");

            // Crash Node 2
            node2.destroyForcibly();
            assertThat(node2.waitFor(HANG_GUARD.toSeconds(), TimeUnit.SECONDS)).as("Node 2 should die").isTrue();
            System.out.println("  ✓ Node 2 crashed");

            // Node 1 runs on alone
            assertThat(NodeLogs.pollForNewMarker(logFiles.get(0), "LAMPORT_CLOCK:", HANG_GUARD))
                .as("Node 1 should keep ticking in cycle " + cycle)
                .isTrue();
            assertThat(processes.get(0).isAlive()).as("Node 1 should survive cycle " + cycle).isTrue();
        }

        NodeLogs.assertBooksBalance(logFiles.get(0), 15, HANG_GUARD);

        System.out.println("✓ Rapid Crash/Recovery Test PASSED");
    }

    /**
     * Start a node process with specified parameters.
     */
    private Process startNodeProcess(int slot, String nodeName, int serverPort, int peerPort, int entityCount)
        throws IOException {
        var javaHome = System.getProperty("java.home");
        var classPath = System.getProperty("java.class.path");
        var logFile = Files.createTempFile("crash-test-" + nodeName.toLowerCase() + "-", ".log");
        allLogs.add(logFile);
        putInSlot(logFiles, slot, logFile);

        var pb = new ProcessBuilder(
            javaHome + "/bin/java",
            "-cp", classPath,
            "com.hellblazer.luciferase.simulation.integration.multiprocess.MigrationTestNode",
            nodeName,
            String.valueOf(serverPort),
            String.valueOf(peerPort),
            String.valueOf(entityCount)
        );

        pb.redirectErrorStream(true);
        pb.redirectOutput(logFile.toFile());

        var process = pb.start();
        putInSlot(processes, slot, process);
        System.out.println("Started " + nodeName + " (PID: " + process.pid() + ", log: " + logFile + ")");
        return process;
    }

    /**
     * Wait for all nodes to report "READY" in their output.
     */
    private boolean waitForNodesReady(Duration timeout) throws Exception {
        var deadline = System.currentTimeMillis() + timeout.toMillis();

        while (System.currentTimeMillis() < deadline) {
            // Check if all processes are still alive
            for (int i = 0; i < processes.size(); i++) {
                var process = processes.get(i);
                if (!process.isAlive()) {
                    System.err.println("ERROR: Process " + i + " terminated unexpectedly");
                    return false;
                }
            }

            // Check if all nodes are ready
            var ready = true;
            for (int i = 0; i < processes.size(); i++) {
                if (!checkLogForMarker(i, "READY")) {
                    ready = false;
                    break;
                }
            }

            if (ready) {
                return true;
            }

            Thread.sleep(100);
        }

        return false;
    }

    /**
     * Poll for a specific marker in a log file.
     */
    private boolean pollForMarker(int logIndex, String marker, Duration timeout) throws Exception {
        var deadline = System.currentTimeMillis() + timeout.toMillis();

        while (System.currentTimeMillis() < deadline) {
            // Check if process is still alive (for crash tests, it might not be)
            if (logIndex < processes.size()) {
                var process = processes.get(logIndex);
                if (!process.isAlive() && checkLogForMarker(logIndex, marker)) {
                    // Process died but marker exists
                    return true;
                }
            }

            if (checkLogForMarker(logIndex, marker)) {
                return true;
            }

            Thread.sleep(200);
        }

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

    private static <T> void putInSlot(List<T> list, int slot, T value) {
        if (slot < list.size()) {
            list.set(slot, value);
        } else {
            list.add(slot, value);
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
