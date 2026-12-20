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

import com.hellblazer.luciferase.simulation.distributed.migration.EntityStoreOperations.Holding;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3d;
import java.util.UUID;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The default {@link EntityStoreOperations#holding}: a snapshot says HELD, and a missing snapshot says UNKNOWN, never
 * NOT_HELD, because a store that does not expose state also returns null (Luciferase-x42ck).
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class EntityStoreOperationsHoldingTest {

    private static EntityStoreOperations store(Function<String, EntitySnapshot> snapshots) {
        return new EntityStoreOperations() {
            @Override public EntitySnapshot getEntitySnapshot(String entityId) { return snapshots.apply(entityId); }
            @Override public boolean removeEntity(String entityId) { return false; }
            @Override public boolean addEntity(EntitySnapshot snapshot) { return false; }
            @Override public boolean isReachable() { return true; }
        };
    }

    @Test
    void aSnapshotMeansHeld() {
        var snap = new EntitySnapshot("e", new Point3d(), "c", UUID.randomUUID(), 1L, 1L, 0L);
        assertEquals(Holding.HELD, store(id -> snap).holding("e"));
    }

    @Test
    void noSnapshotMeansUnknownNotAbsent() {
        assertEquals(Holding.UNKNOWN, store(id -> null).holding("e"));
    }

    @Test
    void aFailingCheckPropagates() {
        assertThrows(IllegalStateException.class, () -> store(id -> {
            throw new IllegalStateException("unreachable");
        }).holding("e"));
    }
}
