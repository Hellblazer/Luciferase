/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify it under
 * the terms of the GNU Affero General Public License as published by the Free
 * Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
 * FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.simulation.distributed.integration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Test suite for HeapMonitor - memory leak detection.
 * The tests that read the heap growth rate or a leak verdict depend on GC behavior and carry the
 * performance tag ({@code testStableMemory}, {@code testGrowingMemory}, {@code testGrowthRate}); the others wait
 * for snapshots by polling (10 s hang guard), not by sleeping.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class HeapMonitorTest {

    private static final long DEADLINE_MS = 10_000;

    /** Wait until the monitor holds {@code count} snapshots, up to the deadline. */
    private void awaitSnapshots(int count) throws InterruptedException {
        var deadline = System.nanoTime() + DEADLINE_MS * 1_000_000L;
        while (monitor.getSnapshots().size() < count) {
            if (System.nanoTime() > deadline) {
                fail("Timed out waiting for " + count + " snapshots; got " + monitor.getSnapshots().size());
            }
            Thread.sleep(5);
        }
    }

    private HeapMonitor monitor;

    @BeforeEach
    void setUp() {
        monitor = new HeapMonitor();
    }

    @AfterEach
    void tearDown() {
        if (monitor != null) {
            monitor.stop();
        }
    }

    @Test
    void testStartStop() {
        monitor.start(100);
        assertTrue(monitor.isRunning(), "Monitor should be running after start");

        monitor.stop();
        assertFalse(monitor.isRunning(), "Monitor should not be running after stop");
    }

    @Test
    void testSnapshotCollection() throws InterruptedException {
        // The monitor reads its injected clock for each snapshot's time stamp, so a fixed clock shows it
        var clock = new com.hellblazer.luciferase.common.time.TestClock(5_000L);
        monitor.setClock(clock);
        monitor.start(50);
        awaitSnapshots(3);

        var snapshots = monitor.getSnapshots();
        long previous = Long.MIN_VALUE;
        for (var snapshot : snapshots) {
            assertEquals(5_000L, snapshot.timestamp(), "each time stamp comes from the injected clock");
            assertTrue(snapshot.timestamp() >= previous, "time stamps do not decrease");
            previous = snapshot.timestamp();
            assertTrue(snapshot.heapUsage() > 0, "each snapshot records the heap in use");
        }
        assertTrue(monitor.getPeakMemory() >= snapshots.stream().mapToLong(m -> m.heapUsage()).max().getAsLong(),
                   "the peak covers every snapshot taken");
    }

    @Test
    void testPeakMemory() throws InterruptedException {
        monitor.start(50);
        awaitSnapshots(1);

        var peakMemory = monitor.getPeakMemory();
        assertTrue(peakMemory > 0, "Peak memory should be positive");
    }

    @Test
    void testCurrentMemory() {
        monitor.start(50);

        var currentMemory = monitor.getCurrentMemory();
        assertTrue(currentMemory > 0, "Current memory should be positive");
    }

    @Test
    @Tag("performance")
    void testStableMemory() throws InterruptedException {
        monitor.start(50);
        Thread.sleep(300);

        var growthRate = monitor.getGrowthRate();
        assertFalse(monitor.hasLeak(1_000_000), "Should not detect leak with stable memory");
    }

    @Test
    @Tag("performance")
    void testGrowingMemory() throws InterruptedException {
        // Stabilize heap before starting
        System.gc();
        Thread.sleep(100);

        // Allocate baseline to hold
        var baseline = new ArrayList<byte[]>();
        for (int i = 0; i < 5; i++) {
            baseline.add(new byte[1024 * 1024]); // 5MB baseline
        }

        monitor.start(100); // Longer interval for more stable regression
        Thread.sleep(200); // Let monitor establish baseline

        var leakList = new ArrayList<byte[]>();
        for (int i = 0; i < 20; i++) {
            leakList.add(new byte[10 * 1024 * 1024]); // 10MB per iteration for very strong signal
            Thread.sleep(100);
        }

        var growthRate = monitor.getGrowthRate();
        assertTrue(growthRate > 0, "Growth rate should be positive with growing memory");
        assertTrue(monitor.hasLeak(100_000), "Should detect leak with growing memory");
    }

    @Test
    @Tag("performance")
    void testGrowthRate() throws InterruptedException {
        // Stabilize heap before starting
        System.gc();
        Thread.sleep(100);

        // Allocate baseline to hold
        var baseline = new ArrayList<byte[]>();
        for (int i = 0; i < 5; i++) {
            baseline.add(new byte[1024 * 1024]); // 5MB baseline
        }

        monitor.start(100); // Longer interval for more stable regression
        Thread.sleep(200); // Let monitor establish baseline

        var leakList = new ArrayList<byte[]>();
        for (int i = 0; i < 15; i++) {
            leakList.add(new byte[10 * 1024 * 1024]); // 10MB per iteration for very strong signal
            Thread.sleep(100);
        }

        var growthRate = monitor.getGrowthRate();
        assertTrue(growthRate > 0, "Growth rate should be positive");
    }

    @Test
    void testMultipleSnapshots() throws InterruptedException {
        monitor.start(50);
        awaitSnapshots(4);

        var snapshots = monitor.getSnapshots();
        assertTrue(snapshots.size() >= 4, "Should have multiple snapshots");

        for (int i = 1; i < snapshots.size(); i++) {
            var prev = snapshots.get(i - 1);
            var curr = snapshots.get(i);
            assertTrue(curr.timestamp() >= prev.timestamp(),
                       "Snapshots should be in chronological order");
        }
    }

    @Test
    void testGetSnapshots() throws InterruptedException {
        monitor.start(50);
        awaitSnapshots(1);

        var snapshots = monitor.getSnapshots();
        assertFalse(snapshots.isEmpty(), "Should have collected snapshots");

        for (var snapshot : snapshots) {
            assertTrue(snapshot.timestamp() > 0, "Snapshot timestamp should be valid");
            assertTrue(snapshot.heapUsage() > 0 && snapshot.heapUsage() <= Runtime.getRuntime().maxMemory(),
                       "Heap usage should be a reading of this JVM's heap: " + snapshot.heapUsage());
        }
    }

    @Test
    void testCleanUp() throws InterruptedException {
        monitor.start(50);
        awaitSnapshots(1);

        assertTrue(monitor.getSnapshots().size() > 0, "Should have snapshots before cleanup");

        monitor.stop();

        assertFalse(monitor.isRunning(), "Monitor should be stopped");
    }
}
