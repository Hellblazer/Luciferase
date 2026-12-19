/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase Simulation Framework.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program.  If not, see
 * <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.simulation.metrics;

import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Luciferase-0frcy.114: getSnapshot() is a best-effort (not strictly consistent) snapshot — it
 * performs three weakly-consistent reads over two ConcurrentHashMaps. The contract: it must never
 * throw under concurrent mutation, and must always return a structurally valid snapshot
 * (non-negative aggregates). The Javadoc now documents this as best-effort rather than consistent.
 */
class ObservabilityMetricsSnapshotConsistencyTest {

    private static final int BUBBLES       = 500;
    private static final int WRITES        = 20_000;
    private static final int SNAPSHOTS     = 2_000;
    private static final float UTILIZATION = 5_000_000f / 16_000_000f;

    @Test
    void getSnapshotIsSafeUnderConcurrentMutation() throws InterruptedException {
        var metrics = new ObservabilityMetrics();
        var start = new CountDownLatch(1);
        var error = new AtomicReference<Throwable>();

        // A fixed key set keeps getSnapshot() cost constant: the writer inserts the 500 bubbles during the
        // first 500 writes and updates them afterwards, so the reader sees both inserts and updates.
        var ids = new UUID[BUBBLES];
        for (int i = 0; i < BUBBLES; i++) {
            ids[i] = new UUID(0L, i);
        }

        var writer = new Thread(() -> {
            try {
                start.await();
                for (int i = 0; i < WRITES && error.get() == null; i++) {
                    var id = ids[i % BUBBLES];
                    metrics.recordAnimatorFrame(id, 5_000_000L, 16_000_000L);
                    metrics.recordNeighborCount(id, i % 7);
                }
            } catch (Throwable t) {
                error.compareAndSet(null, t);
            }
        }, "snapshot-writer");

        var reader = new Thread(() -> {
            try {
                start.await();
                for (int i = 0; i < SNAPSHOTS && error.get() == null; i++) {
                    var snap = metrics.getSnapshot();
                    assertNotNull(snap);
                    assertTrue(snap.activeBubbleCount() >= 0 && snap.activeBubbleCount() <= BUBBLES,
                               "activeBubbleCount out of range: " + snap.activeBubbleCount());
                    assertTrue(snap.totalVonNeighbors() >= 0 && snap.totalVonNeighbors() <= BUBBLES * 6,
                               "totalVonNeighbors out of range: " + snap.totalVonNeighbors());
                    // every recorded frame has the same utilization, so the average is 0 (no frames yet) or that value
                    var avg = snap.avgAnimatorUtilization();
                    assertTrue(avg == 0.0f || Math.abs(avg - UTILIZATION) < 1e-4f,
                               "avgAnimatorUtilization must be 0 or " + UTILIZATION + ": " + avg);
                }
            } catch (Throwable t) {
                error.compareAndSet(null, t);
            }
        }, "snapshot-reader");
        writer.setDaemon(true);
        reader.setDaemon(true);

        writer.start();
        reader.start();
        start.countDown();
        writer.join(TimeUnit.SECONDS.toMillis(60));
        reader.join(TimeUnit.SECONDS.toMillis(60));

        assertFalse(writer.isAlive(), "writer thread must finish within the 60 s hang guard");
        assertFalse(reader.isAlive(), "reader thread must finish within the 60 s hang guard");
        if (error.get() != null) {
            fail("getSnapshot must be safe (no exception) under concurrent mutation: " + error.get(), error.get());
        }

        // Quiescent snapshot is exact: write i touched bubble i % BUBBLES, so the last write to bubble j is
        // i = WRITES - BUBBLES + j and left its neighbour count at i % 7.
        var expectedNeighbors = 0;
        for (int j = 0; j < BUBBLES; j++) {
            expectedNeighbors += (WRITES - BUBBLES + j) % 7;
        }
        var finalSnap = metrics.getSnapshot();
        assertEquals(BUBBLES, finalSnap.activeBubbleCount());
        assertEquals(expectedNeighbors, finalSnap.totalVonNeighbors());
        assertEquals(UTILIZATION, finalSnap.avgAnimatorUtilization(), 1e-4f);
    }
}
