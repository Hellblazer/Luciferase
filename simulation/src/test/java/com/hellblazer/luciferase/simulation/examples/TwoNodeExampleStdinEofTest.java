/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 * Part of Luciferase Simulation Framework. Licensed under AGPL v3.0.
 */

package com.hellblazer.luciferase.simulation.examples;

import com.hellblazer.luciferase.simulation.ChildPorts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A TwoNodeExample child started with {@code -Dtwonode.exitOnStdinEof=true} exits when its stdin reaches
 * end of input. TwoNodeExampleTest starts its nodes that way: if the test JVM is killed or its fork times
 * out, the operating system closes the pipes to the children, and without this they would run forever.
 *
 * <p>The test starts both nodes, waits for READY on both, closes the stdin of Node1 only, and waits for
 * Node1 to exit. Node2 must keep running, which shows that the exit follows the closed stdin and not a
 * crash. The deadlines are hang guards, not speed bounds.
 *
 * @author hal.hildebrand
 */
@Tag("integration")
public class TwoNodeExampleStdinEofTest {

    /** Ceiling on startup of both nodes together: one deadline, shared by the two READY waits. */
    private static final Duration READY_TIMEOUT = Duration.ofSeconds(60);

    /** Ceiling on the exit of a node after its stdin is closed. */
    private static final Duration EXIT_TIMEOUT = Duration.ofSeconds(60);

    private final List<Process> processes = new ArrayList<>();
    private final List<Path> logFiles = new ArrayList<>();

    @AfterEach
    void cleanup() throws Exception {
        for (var process : processes) {
            if (process.isAlive()) {
                process.destroyForcibly();
                assertTrue(process.waitFor(60, TimeUnit.SECONDS), "timed out");
            }
        }
        processes.clear();
        for (var logFile : logFiles) {
            Files.deleteIfExists(logFile);
        }
        logFiles.clear();
    }

    @Test
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    void nodeExitsWhenStdinCloses() throws Exception {
        var node1 = startNode("Node1");
        var node2 = startNode("Node2");
        ChildPorts.introduce(node1, logFiles.get(0), node2, logFiles.get(1), READY_TIMEOUT);

        // One deadline for both nodes, so the waits (60 s) plus the exit wait (60 s) stay inside the
        // 180 s @Timeout; two separate 60 s waits would use up all of it before the exit wait began.
        var readyBy = System.nanoTime() + READY_TIMEOUT.toNanos();
        assertThat(waitForMarker(0, node1, "READY", Duration.ofNanos(Math.max(0, readyBy - System.nanoTime()))))
            .as("Node1 ready").isTrue();
        assertThat(waitForMarker(1, node2, "READY", Duration.ofNanos(Math.max(0, readyBy - System.nanoTime()))))
            .as("Node2 ready").isTrue();

        node1.getOutputStream().close();

        assertThat(node1.waitFor(EXIT_TIMEOUT.toSeconds(), TimeUnit.SECONDS))
            .as("Node1 should exit within %s of its stdin closing; log:%n%s", EXIT_TIMEOUT, log(0))
            .isTrue();
        assertThat(node1.exitValue()).as("Node1 exit value; log:%n%s", log(0)).isZero();
        assertThat(node2.isAlive()).as("Node2 keeps running, its stdin is still open; log:%n%s", log(1)).isTrue();
    }

    /**
     * A node started with peer port 0 waits for its parent to write one. A parent that never does must not leave it
     * waiting for good.
     */
    @Test
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    void nodeGivesUpWhenNoPeerPortArrives() throws Exception {
        var node = startNode("Node1", "-Dtwonode.peerPortTimeoutMs=500");

        assertThat(node.waitFor(EXIT_TIMEOUT.toSeconds(), TimeUnit.SECONDS))
            .as("the node should exit without a PEER line; log:%n%s", log(0))
            .isTrue();
        assertThat(node.exitValue()).as("exit value; log:%n%s", log(0)).isEqualTo(1);
        assertThat(log(0)).contains("No PEER <port> on stdin within 500 ms");
    }

    private Process startNode(String nodeName, String... jvmOptions) throws IOException {
        var logFile = Files.createTempFile("two-node-eof-" + nodeName.toLowerCase() + "-", ".log");
        logFiles.add(logFile);
        var command = new ArrayList<>(List.of(System.getProperty("java.home") + "/bin/java",
                                              "-Dtwonode.exitOnStdinEof=true"));
        command.addAll(List.of(jvmOptions));
        command.addAll(List.of("-cp", System.getProperty("java.class.path"),
                               "com.hellblazer.luciferase.simulation.examples.TwoNodeExample", nodeName, "0", "0"));
        var pb = new ProcessBuilder(command);
        pb.redirectErrorStream(true);
        pb.redirectOutput(logFile.toFile());
        var process = pb.start();
        processes.add(process);
        return process;
    }

    /** Poll the node's log for a marker until the deadline; false when the node dies or the deadline passes. */
    private boolean waitForMarker(int index, Process node, String marker, Duration timeout) throws Exception {
        var deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (Files.readString(logFiles.get(index)).contains(marker)) {
                return true;
            }
            if (!node.isAlive()) {
                return false;
            }
            Thread.sleep(100);
        }
        return false;
    }

    private String log(int index) {
        try {
            return Files.readString(logFiles.get(index));
        } catch (IOException e) {
            return "(log unreadable: " + e.getMessage() + ")";
        }
    }
}
