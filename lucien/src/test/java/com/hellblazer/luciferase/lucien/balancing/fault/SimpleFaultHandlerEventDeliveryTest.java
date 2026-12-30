// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.balancing.fault;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * When {@link SimpleFaultHandler} delivers to its subscribers: between start and stop, and not outside that time,
 * though the status of a partition changes either way.
 */
class SimpleFaultHandlerEventDeliveryTest {

    @Test
    void eventsAreDeliveredOnlyWhileTheHandlerRuns() {
        var handler = new SimpleFaultHandler(FaultConfiguration.defaultConfig());
        var partition = UUID.randomUUID();
        var events = new ArrayList<PartitionChangeEvent>();
        handler.subscribeToChanges(events::add);

        handler.markHealthy(partition);
        handler.reportBarrierTimeout(partition);
        assertEquals(PartitionStatus.SUSPECTED, handler.checkHealth(partition));
        assertEquals(0, events.size(), "nothing before start");

        handler.start();
        assertEquals(0, events.size(), "and nothing saved up for it");
        handler.reportBarrierTimeout(partition);
        assertEquals(1, events.size());
        assertEquals(PartitionStatus.SUSPECTED, events.get(0).oldStatus());
        assertEquals(PartitionStatus.FAILED, events.get(0).newStatus());

        handler.stop();
        handler.markHealthy(partition);
        assertEquals(PartitionStatus.HEALTHY, handler.checkHealth(partition));
        assertEquals(1, events.size(), "nothing after stop");

        handler.start();
        handler.reportSyncFailure(partition);
        assertEquals(PartitionStatus.SUSPECTED, handler.checkHealth(partition));
        assertEquals(1, events.size(), "stop dropped the subscription");
    }
}
