/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 * Part of Luciferase Simulation Framework. Licensed under AGPL v3.0.
 */

package com.hellblazer.luciferase.simulation.integration.multiprocess;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What the multi-process tests read from a {@link MigrationTestNode}'s log.
 */
final class NodeLogs {

    private NodeLogs() {
    }

    /** Poll until the log holds a line with the marker that it did not hold when this was called. */
    static boolean pollForNewMarker(Path log, String marker, Duration timeout) throws Exception {
        var seen = count(log, marker);
        var deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (count(log, marker) > seen) {
                return true;
            }
            Thread.sleep(100);
        }
        return false;
    }

    /**
     * The node's latest reported entity count is its initial count, less what it sent, plus what it received, up to
     * that report. It waits for a report made after this call.
     */
    static void assertBooksBalance(Path log, int initial, Duration timeout) throws Exception {
        assertThat(pollForNewMarker(log, "ENTITY_COUNT:", timeout)).as("a fresh entity count").isTrue();
        var lines = Files.readAllLines(log);
        var last = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).contains("ENTITY_COUNT:")) {
                last = i;
            }
        }
        var upTo = lines.subList(0, last + 1);
        var sent = upTo.stream().filter(line -> line.contains("ENTITY_MIGRATED:")).count();
        var received = upTo.stream().filter(line -> line.contains("ENTITY_ARRIVED")).count();
        var reported = Integer.parseInt(lines.get(last).split("ENTITY_COUNT:")[1].trim().split("\\s+")[0]);
        System.out.println("Node books: " + initial + " - " + sent + " sent + " + received + " received = " + reported);
        assertThat((long) reported).as("entity count against the node's own record").isEqualTo(initial - sent + received);
    }

    private static long count(Path log, String marker) throws IOException {
        try (var lines = Files.lines(log)) {
            return lines.filter(line -> line.contains(marker)).count();
        }
    }
}
