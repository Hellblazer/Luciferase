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

    /** What the node holds by its own record: its initial count, less what it sent, plus what it received. */
    static long held(Path log, int initial) throws IOException {
        return initial - count(log, "ENTITY_MIGRATED:") + count(log, "ENTITY_ARRIVED");
    }

    /** The number of entities the node last reported. */
    static int lastEntityCount(Path log) throws IOException {
        var lines = Files.readAllLines(log);
        for (int i = lines.size() - 1; i >= 0; i--) {
            if (lines.get(i).contains("ENTITY_COUNT:")) {
                return Integer.parseInt(lines.get(i).split("ENTITY_COUNT:")[1].trim().split("\\s+")[0]);
            }
        }
        throw new IllegalStateException("No entity count in " + log);
    }

    static long sent(Path log) throws IOException {
        return count(log, "ENTITY_MIGRATED:");
    }

    static long arrived(Path log) throws IOException {
        return count(log, "ENTITY_ARRIVED");
    }

    /**
     * The two nodes' entity counts, read on a matched cut: the node in {@code first} has sent since the cut's start
     * exactly what the node in {@code second} has taken in, and the reverse, and each has reported its count after the
     * last of those lines. A count alone is up to a second old, so two counts read at any moment can hide a lost entity
     * or show one twice.
     *
     * @param first          the node that was running before the second one started
     * @param sentBefore     what the first node had sent when the second one started
     * @param arrivedBefore  what the first node had taken in when the second one started
     * @param second         the log of the second node, whose sends and arrivals are all counted
     * @return the sum of the two counts
     */
    static int matchedTotal(Path first, long sentBefore, long arrivedBefore, Path second, Duration timeout)
    throws Exception {
        var deadline = System.nanoTime() + timeout.toNanos();
        var seen = "";
        while (System.nanoTime() < deadline) {
            var one = Books.of(first);
            var two = Books.of(second);
            if (one.counted() && two.counted() && one.sent() - sentBefore == two.arrived()
                && two.sent() == one.arrived() - arrivedBefore) {
                System.out.println("Matched cut: " + one + " and " + two);
                return one.count() + two.count();
            }
            seen = one + " and " + two;
            Thread.sleep(50);
        }
        throw new AssertionError("The nodes' sends and arrivals never matched with a count after them: " + seen
                                 + " (from " + sentBefore + " sent and " + arrivedBefore + " arrived)");
    }

    /** One reading of a log. {@code counted} is whether a count follows the last send or arrival. */
    private record Books(long sent, long arrived, int count, boolean counted) {
        static Books of(Path log) throws IOException {
            var sent = 0L;
            var arrived = 0L;
            var count = -1;
            var counted = false;
            for (var line : Files.readAllLines(log)) {
                if (line.contains("ENTITY_MIGRATED:")) {
                    sent++;
                    counted = false;
                } else if (line.contains("ENTITY_ARRIVED")) {
                    arrived++;
                    counted = false;
                } else if (line.contains("ENTITY_COUNT:")) {
                    var value = line.split("ENTITY_COUNT:")[1].trim();
                    if (!value.isEmpty()) { // a line still being written
                        count = Integer.parseInt(value.split("\\s+")[0]);
                        counted = true;
                    }
                }
            }
            return new Books(sent, arrived, count, counted);
        }
    }

    private static long count(Path log, String marker) throws IOException {
        try (var lines = Files.lines(log)) {
            return lines.filter(line -> line.contains(marker)).count();
        }
    }
}
