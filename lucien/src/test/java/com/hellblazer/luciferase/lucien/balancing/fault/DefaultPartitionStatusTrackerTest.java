/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.balancing.fault;

import com.hellblazer.luciferase.common.time.TestClock;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The history that {@link DefaultPartitionStatusTracker} keeps is of the changes of status that happened, stamped by
 * the clock it was given.
 */
class DefaultPartitionStatusTrackerTest {

    private static final long START = 1_000L;

    private final TestClock                     clock   = new TestClock(START);
    private final DefaultPartitionStatusTracker tracker = tracker(clock);
    private final UUID                          id      = UUID.randomUUID();

    private static DefaultPartitionStatusTracker tracker(TestClock clock) {
        var tracker = new DefaultPartitionStatusTracker(FaultConfiguration.defaultConfig());
        tracker.setClock(clock);
        return tracker;
    }

    private List<PartitionStatus> history() {
        return tracker.getStatusHistory(id).stream().map(PartitionStatusTracker.StatusHistoryEntry::status).toList();
    }

    @Test
    void aReportIsRecordedAsTheStatusItLedTo() {
        tracker.reportBarrierTimeout(id);
        assertEquals(List.of(PartitionStatus.SUSPECTED), history(), "one timeout does not fail a partition");

        tracker.reportSyncFailure(id);
        assertEquals(List.of(PartitionStatus.SUSPECTED, PartitionStatus.FAILED), history());
        assertEquals(2, tracker.getTransitionCount(id));
    }

    @Test
    void whatChangesNothingIsNotRecorded() {
        tracker.markHealthy(id);
        tracker.markHealthy(id);
        assertEquals(List.of(PartitionStatus.HEALTHY), history(), "registered, then as it was");

        tracker.reportPartitionFailed(id);
        tracker.reportPartitionFailed(id);
        tracker.reportHeartbeatFailure(id, UUID.randomUUID());
        tracker.reportBarrierTimeout(id);
        tracker.notifyRecoveryComplete(id, false);

        assertEquals(PartitionStatus.FAILED, tracker.checkHealth(id));
        assertEquals(List.of(PartitionStatus.HEALTHY, PartitionStatus.FAILED), history());
        assertEquals(2, tracker.getTransitionCount(id));
    }

    @Test
    void everyRouteToAStatusIsRecorded() {
        tracker.reportHeartbeatFailure(id);
        tracker.reportPartitionFailed(id);
        clock.advance(500);
        tracker.notifyRecoveryComplete(id, true);
        clock.advance(200);

        assertEquals(List.of(PartitionStatus.SUSPECTED, PartitionStatus.FAILED, PartitionStatus.HEALTHY), history());
        assertEquals(Duration.ofMillis(200), tracker.getTimeSinceLastHealthy(id), "healthy since the recovery");
    }

    @Test
    void theGivenClockStampsTheHistoryTheViewAndTheEvents() {
        tracker.start();
        var events = new ArrayList<Long>();
        tracker.subscribeToChanges(event -> events.add(event.timestamp()));

        tracker.markHealthy(id);
        clock.advance(50);
        tracker.reportBarrierTimeout(id);

        assertEquals(List.of(START, START + 50), events);
        assertEquals(START + 50, tracker.getPartitionView(id).lastSeenMs());
        assertEquals(List.of(Instant.ofEpochMilli(START), Instant.ofEpochMilli(START + 50)),
                     tracker.getStatusHistory(id)
                            .stream()
                            .map(PartitionStatusTracker.StatusHistoryEntry::timestamp)
                            .toList());
    }
}
