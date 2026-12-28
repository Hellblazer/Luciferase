/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.balancing.fault;

import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Turns partition membership into the node heartbeats of a {@link DefaultFaultHandler}: each present node is recorded
 * as heard from, and each node seen before and now absent is reported as failed, so the handler suspects a partition
 * when most of its known nodes are absent. An absent node is reported again at each change while it stays absent, so
 * that it still counts after {@link FaultHandler#markHealthy} forgot the reports.
 * <p>
 * The return of nodes does not restore a suspected partition, even when every known node is present again: a partition
 * is also suspected for barrier timeouts and sync failures, which membership says nothing about. It stays SUSPECTED,
 * and {@link DefaultFaultHandler#checkTimeouts} fails it once its confirmation time has passed, unless
 * {@link FaultHandler#markHealthy} is called.
 * <p>
 * Nothing in main code constructs this class yet. Whatever wires it also has to call
 * {@link DefaultFaultHandler#startMonitoring} and then {@link DefaultFaultHandler#checkTimeouts} on a schedule
 * ({@code checkTimeouts} returns at once until monitoring has started), or a suspected partition is never failed by
 * time.
 * <p>
 * A node once seen stays known, here and in the handler, so one that leaves for good keeps counting against its
 * partition.
 * <p>
 * Thread-safe. No lock is held while the handler is called; changes of one partition delivered at the same time may be
 * applied in either order, so a source delivers them one at a time, as a view does.
 *
 * @author hal.hildebrand
 */
public class HeartbeatMembershipAdapter implements PartitionMembershipListener {

    private final DefaultFaultHandler  handler;
    private final Map<UUID, Set<UUID>> known = new ConcurrentHashMap<>();

    public HeartbeatMembershipAdapter(DefaultFaultHandler handler) {
        this.handler = Objects.requireNonNull(handler, "handler must not be null");
    }

    @Override
    public void membershipChanged(UUID partitionId, Set<UUID> presentNodes) {
        Objects.requireNonNull(partitionId, "partitionId must not be null");
        var present = Set.copyOf(presentNodes);
        var seen = known.computeIfAbsent(partitionId, id -> ConcurrentHashMap.newKeySet());
        seen.addAll(present);
        var absent = new HashSet<>(seen);
        absent.removeAll(present);
        // The present ones first: the majority the failures are judged against includes them
        present.forEach(node -> handler.recordNodeHeartbeat(partitionId, node));
        absent.forEach(node -> handler.reportHeartbeatFailure(partitionId, node));
    }
}
