/*
 * Copyright (c) 2025 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.lucien.balancing.fault;

import com.hellblazer.luciferase.common.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Default implementation of PartitionStatusTracker.
 *
 * <p>Extends SimpleFaultHandler with time-based health tracking and status history.
 * Maintains a complete audit trail of partition status transitions for diagnostic
 * analysis and recovery planning.
 *
 * <p><b>Thread-Safe</b>: Uses ConcurrentHashMap and CopyOnWriteArrayList for
 * thread-safe concurrent access.
 */
public class DefaultPartitionStatusTracker extends SimpleFaultHandler
        implements PartitionStatusTracker {

    private volatile Clock clock = Clock.system();

    // Per-partition tracking
    private final Map<UUID, List<StatusHistoryEntry>> statusHistory =
            new ConcurrentHashMap<>();
    private final Map<UUID, Instant> lastHealthyTime = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> transitionCounts = new ConcurrentHashMap<>();

    /**
     * Create a new DefaultPartitionStatusTracker with default configuration.
     */
    public DefaultPartitionStatusTracker() {
        super(FaultConfiguration.defaultConfig());
    }

    /**
     * Create a new DefaultPartitionStatusTracker with specific configuration.
     *
     * @param config fault detection configuration
     */
    public DefaultPartitionStatusTracker(FaultConfiguration config) {
        super(config);
    }

    /**
     * Sets the one clock: it stamps the status changes, the views and events of {@link SimpleFaultHandler}, the history,
     * and the "now" that {@link #getTimeSinceLastHealthy} measures to.
     */
    @Override
    public void setClock(Clock clock) {
        super.setClock(clock);
        this.clock = clock;
    }

    @Override
    public Duration getTimeSinceLastHealthy(UUID partitionId) {
        Objects.requireNonNull(partitionId, "partitionId must not be null");

        var lastHealthy = lastHealthyTime.get(partitionId);
        if (lastHealthy == null) {
            // Never marked healthy, return 0
            return Duration.ZERO;
        }

        var now = Instant.ofEpochMilli(clock.currentTimeMillis());
        return Duration.between(lastHealthy, now);
    }

    @Override
    public List<StatusHistoryEntry> getStatusHistory(UUID partitionId) {
        Objects.requireNonNull(partitionId, "partitionId must not be null");
        return new ArrayList<>(statusHistory.getOrDefault(partitionId, List.of()));
    }

    @Override
    public boolean isStale(UUID partitionId, Duration threshold) {
        Objects.requireNonNull(partitionId, "partitionId must not be null");
        Objects.requireNonNull(threshold, "threshold must not be null");

        var timeSince = getTimeSinceLastHealthy(partitionId);
        return timeSince.compareTo(threshold) > 0;
    }

    @Override
    public int getTransitionCount(UUID partitionId) {
        Objects.requireNonNull(partitionId, "partitionId must not be null");
        return transitionCounts.getOrDefault(partitionId, 0);
    }

    @Override
    public void markHealthy(UUID partitionId) {
        Objects.requireNonNull(partitionId, "partitionId must not be null");

        super.markHealthy(partitionId);

        // Also when the partition was healthy already, which is no change of status
        lastHealthyTime.put(partitionId, Instant.ofEpochMilli(clock.currentTimeMillis()));
    }

    /** Records the change in the history, and counts it as a transition. */
    @Override
    protected void statusChanged(PartitionChangeEvent event) {
        var at = Instant.ofEpochMilli(event.timestamp());
        if (event.newStatus() == PartitionStatus.HEALTHY) {
            lastHealthyTime.put(event.partitionId(), at);
        }
        statusHistory.computeIfAbsent(event.partitionId(), k -> new CopyOnWriteArrayList<>())
                     .add(new StatusHistoryEntry(event.newStatus(), at, event.reason()));
        transitionCounts.merge(event.partitionId(), 1, Integer::sum);
    }
}
