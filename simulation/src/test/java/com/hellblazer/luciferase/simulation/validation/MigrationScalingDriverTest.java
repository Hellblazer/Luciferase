// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.validation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Runs {@code scripts/test-migration-scaling-extended.sh} against a stand-in {@code mvnw}, so the driver's handling of
 * its node processes is checked without a build or a benchmark (Luciferase-8znoq.64). The stand-in records which
 * process launched each node. Node2 reports READY and stays up; Node1 exits at once, which makes the driver give up.
 */
@Timeout(60)
class MigrationScalingDriverTest {

    private static final String FAKE_MVNW = """
        #!/bin/sh
        here=$(dirname "$0")
        for arg in "$@"; do
            case "$arg" in -Dexec.args=*) node=${arg#-Dexec.args=}; node=${node%% *} ;; esac
        done
        ps -o comm= -p "$PPID" > "$here/$node.parent"
        echo $$ > "$here/$node.pid"
        if [ "$node" = Node2 ]; then
            echo READY
            exec sleep 300
        fi
        exit 1
        """;

    @Test
    void everyNodeRunsUnderATimeLimitAndNoneOutlivesTheDriver(@TempDir Path root) throws Exception {
        var script = Files.readString(Path.of("scripts", "test-migration-scaling-extended.sh"));
        var portCheck = "port_in_use() { (exec 3<>\"/dev/tcp/127.0.0.1/$1\") 2>/dev/null; }";
        assertTrue(script.contains(portCheck), "The stand-in run replaces the port check; its text has changed");
        var scripts = Files.createDirectories(root.resolve("simulation").resolve("scripts"));
        var driver = scripts.resolve("driver.sh");
        // The stand-in nodes open no ports, so whatever else listens on 9000 or 9001 does not matter
        Files.writeString(driver, script.replace(portCheck, "port_in_use() { return 1; }"));
        var mvnw = root.resolve("mvnw");
        Files.writeString(mvnw, FAKE_MVNW);
        assertTrue(mvnw.toFile().setExecutable(true));

        var output = root.resolve("driver.log");
        var process = new ProcessBuilder("bash", driver.toString()).redirectErrorStream(true)
                                                                   .redirectOutput(output.toFile())
                                                                   .start();
        try {
            assertTrue(process.waitFor(45, TimeUnit.SECONDS), () -> "The driver did not finish: " + read(output));
            assertTrue(read(output).contains("Node1 did not print READY"),
                       () -> "The driver must report Node1's failure: " + read(output));
            for (var node : new String[] { "Node2", "Node1" }) {
                var parent = Files.readString(root.resolve(node + ".parent")).strip();
                assertTrue(parent.endsWith("timeout"), node + " must run under timeout, its parent was " + parent);
            }
            var node2 = Long.parseLong(Files.readString(root.resolve("Node2.pid")).strip());
            assertFalse(ProcessHandle.of(node2).map(ProcessHandle::isAlive).orElse(false),
                        "The driver must stop the node it left running");
        } finally {
            process.destroyForcibly();
            var pid = root.resolve("Node2.pid");
            if (Files.exists(pid)) {
                ProcessHandle.of(Long.parseLong(Files.readString(pid).strip())).ifPresent(ProcessHandle::destroyForcibly);
            }
        }
    }

    private static String read(Path log) {
        try {
            return Files.readString(log);
        } catch (IOException e) {
            return e.toString();
        }
    }
}
