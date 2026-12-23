// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.validation;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Runs the two migration scaling drivers against a stand-in {@code mvnw}, so their handling of the node processes and
 * their exit status are checked without a build or a benchmark (Luciferase-8znoq.64). The stand-in records which
 * process launched each node; Node2 reports READY and stays up, and Node1 does what {@code FAKE_NODE1} says. A
 * stand-in {@code pkill} comes first on the path, so no run can end a process it did not start.
 */
@Timeout(60)
class MigrationScalingDriverTest {

    private static final String SIMPLE   = "test-migration-scaling.sh";
    private static final String EXTENDED = "test-migration-scaling-extended.sh";

    private static final String FAKE_MVNW = """
        #!/bin/sh
        here=$(dirname "$0")
        for arg in "$@"; do
            case "$arg" in -Dexec.args=*) node=${arg#-Dexec.args=}; node=${node%% *} ;; esac
        done
        ps -o comm= -p "$PPID" >> "$here/$node.parent"
        ps -ww -o args= -p "$PPID" >> "$here/$node.command"
        echo $$ >> "$here/$node.pid"
        if [ "$node" = Node1 ] && [ "$FAKE_NODE1" = never-ready ]; then
            exit 1
        fi
        echo READY
        case "$FAKE_NODE1" in
            report|send-failed|send-refused) echo "[$node] MIGRATION_COUNT: 100" ;;
            one-silent) if [ "$node" = Node2 ]; then echo "[$node] MIGRATION_COUNT: 100"; fi ;;
        esac
        if [ "$node" = Node1 ] && [ "$FAKE_NODE1" = send-failed ]; then
            echo "ERROR c.h.l.s.d.n.GrpcBubbleNetworkChannel - Failed to send EntityDepartureEvent to x after 4 attempt(s)"
        fi
        if [ "$node" = Node1 ] && [ "$FAKE_NODE1" = send-refused ]; then
            echo "ERROR c.h.l.s.d.n.GrpcBubbleNetworkChannel - Failed to send EntityDepartureEvent for e to x: the peer refused it"
        fi
        if [ "$node" = Node1 ] && [ "$FAKE_NODE1" = crash ]; then
            exit 1
        fi
        exec sleep 300
        """;

    private static final String FAKE_PKILL = """
        #!/bin/sh
        echo "$@" >> "$(dirname "$0")/../pkill.calls"
        """;

    @ParameterizedTest
    @ValueSource(strings = { SIMPLE, EXTENDED })
    void aNodeThatNeverBecomesReadyFailsTheRun(String driver, @TempDir Path root) throws Exception {
        var run = run(driver, "never-ready", root);

        assertNotEquals(0, run.status, run.output);
        assertTrue(run.output.contains("Node1 did not print READY"), run.output);
    }

    @ParameterizedTest
    @ValueSource(strings = { SIMPLE, EXTENDED })
    void aNodeThatCrashesFailsTheRun(String driver, @TempDir Path root) throws Exception {
        var run = run(driver, "crash", root);

        assertNotEquals(0, run.status, run.output);
        assertTrue(run.output.contains("Node1 crashed"), run.output);
    }

    @ParameterizedTest
    @ValueSource(strings = { SIMPLE, EXTENDED })
    void nodesThatReportNoMigrationFailTheRun(String driver, @TempDir Path root) throws Exception {
        var run = run(driver, "silent", root);

        assertNotEquals(0, run.status, run.output);
        assertTrue(run.output.contains("STALLED"), run.output);
    }

    @ParameterizedTest
    @ValueSource(strings = { SIMPLE, EXTENDED })
    void oneNodeThatReportsNothingFailsTheRun(String driver, @TempDir Path root) throws Exception {
        var run = run(driver, "one-silent", root);

        assertNotEquals(0, run.status, run.output);
        assertTrue(run.output.contains("PARTIAL"), run.output);
    }

    @ParameterizedTest
    @ValueSource(strings = { SIMPLE, EXTENDED })
    void aSendThatFailedFailsTheRun(String driver, @TempDir Path root) throws Exception {
        var run = run(driver, "send-failed", root);

        assertNotEquals(0, run.status, run.output);
        assertTrue(run.output.contains("SEND_FAILED"), run.output);
    }

    @ParameterizedTest
    @ValueSource(strings = { SIMPLE, EXTENDED })
    void aSendThePeerRefusedFailsTheRun(String driver, @TempDir Path root) throws Exception {
        var run = run(driver, "send-refused", root);

        assertNotEquals(0, run.status, run.output);
        assertTrue(run.output.contains("SEND_FAILED"), run.output);
    }

    /** The nodes report the same count at every step, so each driver's own stop rule ends the run at its second. */
    @ParameterizedTest
    @ValueSource(strings = { SIMPLE, EXTENDED })
    void aRunThatReachesItsStopRuleSucceeds(String driver, @TempDir Path root) throws Exception {
        var run = run(driver, "report", root);

        assertEquals(0, run.status, run.output);
        var second = driver.equals(SIMPLE) ? "200" : "25600";
        assertTrue(run.output.contains("Testing with " + second + " entities"),
                   "The first step has nothing to be compared with and must not end the run: " + run.output);
        assertTrue(run.output.contains("STOPPED"), run.output);
    }

    /** 540 s to get ready and then the window: a long window must not be cut off and read as a crash. */
    @ParameterizedTest
    @ValueSource(strings = { SIMPLE, EXTENDED })
    void theNodeTimeLimitGrowsWithTheWindow(String driver, @TempDir Path root) throws Exception {
        // Node1 ends before it is ready, so the window is never waited out
        var run = run(driver, "never-ready", root, 600);

        assertTrue(run.output.contains("Node1 did not print READY"), run.output);
    }

    /** A step must not take the READY a node of the step before left in the log. */
    @ParameterizedTest
    @ValueSource(strings = { SIMPLE, EXTENDED })
    void aReadyAlreadyInTheLogDoesNotCount(String driver, @TempDir Path root) throws Exception {
        var out = Files.createDirectories(root.resolve("simulation").resolve("target").resolve("migration-scaling"));
        Files.writeString(out.resolve(driver.equals(SIMPLE) ? "node1-simple.log" : "node1.log"), "READY\n");

        var run = run(driver, "never-ready", root);

        assertNotEquals(0, run.status, run.output);
        assertTrue(run.output.contains("Node1 did not print READY"), run.output);
    }

    private record Run(int status, String output) {
    }

    /**
     * Run a copy of the driver, then check what every run owes: each node launched under {@code timeout}, none left
     * alive, and no {@code pkill}.
     */
    private static Run run(String driver, String node1, Path root) throws Exception {
        return run(driver, node1, root, 1);
    }

    private static Run run(String driver, String node1, Path root, int window) throws Exception {
        var scripts = Files.createDirectories(root.resolve("simulation").resolve("scripts"));
        copyDrivers(scripts);
        var mvnw = executable(root.resolve("mvnw"), FAKE_MVNW);
        var bin = Files.createDirectories(root.resolve("bin"));
        executable(bin.resolve("pkill"), FAKE_PKILL);
        assertTrue(mvnw.toFile().canExecute());

        var log = root.resolve("driver.log");
        var builder = new ProcessBuilder("bash", scripts.resolve(driver).toString()).redirectErrorStream(true)
                                                                                   .redirectOutput(log.toFile());
        builder.environment().put("PATH", bin + File.pathSeparator + System.getenv("PATH"));
        builder.environment().put("FAKE_NODE1", node1);
        builder.environment().put("WINDOW_SECONDS", Integer.toString(window));
        var process = builder.start();
        try {
            assertTrue(process.waitFor(45, TimeUnit.SECONDS), () -> "The driver did not finish: " + read(log));
            assertFalse(Files.exists(root.resolve("pkill.calls")),
                        () -> "The driver must stop only the nodes it started; it ran pkill " + read(
                        root.resolve("pkill.calls")));
            for (var node : new String[] { "Node2", "Node1" }) {
                for (var command : lines(root.resolve(node + ".command"))) {
                    assertTrue(command.contains(" --kill-after=10 " + (540 + window) + " "),
                               node + "'s time limit: " + command);
                }
                for (var parent : lines(root.resolve(node + ".parent"))) {
                    assertTrue(parent.endsWith("timeout"), node + " must run under timeout, its parent was " + parent);
                }
                // A node that was never launched would pass every check above and below
                assertFalse(lines(root.resolve(node + ".pid")).isEmpty(), node + " was not launched");
                for (var pid : lines(root.resolve(node + ".pid"))) {
                    assertFalse(ProcessHandle.of(Long.parseLong(pid)).map(ProcessHandle::isAlive).orElse(false),
                                "The driver must stop " + node);
                }
            }
            return new Run(process.exitValue(), read(log));
        } finally {
            process.destroyForcibly();
            for (var node : new String[] { "Node2", "Node1" }) {
                for (var pid : lines(root.resolve(node + ".pid"))) {
                    ProcessHandle.of(Long.parseLong(pid)).ifPresent(ProcessHandle::destroyForcibly);
                }
            }
        }
    }

    /**
     * Copy the drivers and what they source. The stand-in nodes open no ports, so the port check is replaced: whatever
     * else listens on 9000 or 9001 does not matter.
     */
    private static void copyDrivers(Path target) throws IOException {
        var portCheck = Pattern.compile("(?m)^port_in_use\\(\\).*$");
        var replaced = false;
        try (var sources = Files.newDirectoryStream(Path.of("scripts"), "*migration-scaling*.sh")) {
            for (var source : sources) {
                var text = Files.readString(source);
                var matcher = portCheck.matcher(text);
                if (matcher.find()) {
                    text = matcher.replaceAll("port_in_use() { return 1; }");
                    replaced = true;
                }
                Files.writeString(target.resolve(source.getFileName()), text);
            }
        }
        assertTrue(replaced, "The stand-in run replaces port_in_use(); no driver defines it any more");
    }

    private static Path executable(Path path, String text) throws IOException {
        Files.writeString(path, text);
        assertTrue(path.toFile().setExecutable(true));
        return path;
    }

    private static List<String> lines(Path file) throws IOException {
        return Files.exists(file) ? Files.readAllLines(file).stream().map(String::strip).toList() : List.of();
    }

    private static String read(Path log) {
        try {
            return Files.readString(log);
        } catch (IOException e) {
            return e.toString();
        }
    }
}
