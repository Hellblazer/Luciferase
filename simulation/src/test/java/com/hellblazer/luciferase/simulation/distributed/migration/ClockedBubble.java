/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.simulation.distributed.migration;

import com.hellblazer.luciferase.simulation.distributed.integration.TestClock;

import javax.vecmath.Point3d;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Entity-tracking bubble for migration safety tests. Unlike the stateless doubles in
 * {@code CrossProcessMigrationTest}, it records which entities it holds, so a test can assert where an
 * entity is after a failed or timed-out migration. Operation latency is simulated by advancing the
 * injected {@link TestClock}, never by sleeping.
 *
 * @author hal.hildebrand
 */
final class ClockedBubble implements BubbleReference, TestableEntityStore {
    final UUID                         id;
    final Map<String, EntitySnapshot>  entities = new ConcurrentHashMap<>();
    private final TestClock            clock;

    /** Clock advance charged to each removeEntity / addEntity / getEntitySnapshot call, in ms. */
    volatile long removeCostMs;
    volatile long addCostMs;
    volatile long snapshotCostMs;
    /** When set, addEntity charges its cost and then returns false without storing. */
    volatile boolean rejectAdds;
    /** When set, addEntity stores the entity and then throws, as a destination that applied the add but lost the reply. */
    volatile boolean throwAfterAdd;
    /** Invoked inside addEntity after the entity is stored (used to inject an in-flight duplicate). */
    volatile Runnable onAdd;

    ClockedBubble(TestClock clock) {
        this.clock = clock;
        this.id = UUID.randomUUID();
    }

    void put(String entityId) {
        entities.put(entityId, new EntitySnapshot(entityId, new Point3d(1, 2, 3), "payload", id, 5L, 2L, 1000L));
    }

    boolean holds(String entityId) {
        return entities.containsKey(entityId);
    }

    @Override public boolean isLocal() { return true; }
    @Override public LocalBubbleReference asLocal() { return null; }
    @Override public RemoteBubbleProxy asRemote() { throw new IllegalStateException("Not remote"); }
    @Override public UUID getBubbleId() { return id; }
    @Override public Point3d getPosition() { return new Point3d(); }
    @Override public Set<UUID> getNeighbors() { return new HashSet<>(); }
    @Override public boolean isReachable() { return true; }

    @Override
    public EntitySnapshot getEntitySnapshot(String entityId) {
        clock.advance(snapshotCostMs);
        return entities.get(entityId);
    }

    @Override
    public boolean removeEntity(String entityId) {
        clock.advance(removeCostMs);
        return entities.remove(entityId) != null;
    }

    @Override
    public boolean addEntity(EntitySnapshot snapshot) {
        clock.advance(addCostMs);
        if (rejectAdds) {
            return false;
        }
        entities.put(snapshot.entityId(), snapshot);
        var hook = onAdd;
        if (hook != null) {
            hook.run();
        }
        if (throwAfterAdd) {
            throw new IllegalStateException("reply lost after the add was applied");
        }
        return true;
    }
}
