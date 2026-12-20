/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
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

package com.hellblazer.luciferase.simulation.ghost;

import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.simulation.bubble.BubbleBounds;
import com.hellblazer.luciferase.simulation.entity.StringEntityID;
import com.hellblazer.luciferase.simulation.events.EntityUpdateEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A bubble that holds no entity has no bounds (Luciferase-59ui2), so the bounds supplier of its
 * {@link GhostStateManager} returns null: the manager must be built, and a ghost's position is then not clamped.
 */
@Timeout(60)
class GhostStateManagerNullBoundsTest {

    private static final long NOW = 1_000L;

    private static GhostStateManager managerWith(Supplier<BubbleBounds> bounds) {
        var manager = new GhostStateManager(bounds, 100);
        manager.setClock(new TestClock(NOW));
        return manager;
    }

    private static Point3f ghostPositionAfterUpdateAt(GhostStateManager manager, Point3f position) {
        var id = new StringEntityID("ghost-1");
        manager.updateGhost(UUID.randomUUID(), new EntityUpdateEvent(id, position, new Point3f(0f, 0f, 0f), NOW, 1L));
        return manager.getGhostPosition(id, NOW);
    }

    @Test
    void aSupplierThatReturnsNullIsAcceptedAtConstruction() {
        assertDoesNotThrow(() -> new GhostStateManager((Supplier<BubbleBounds>) () -> null, 100));
    }

    @Test
    void aGhostIsNotClampedWhenTheBubbleHasNoBounds() {
        var manager = managerWith(() -> null);

        var position = ghostPositionAfterUpdateAt(manager, new Point3f(500f, 600f, 700f));

        assertEquals(new Point3f(500f, 600f, 700f), position, "no bounds, nothing to clamp to");
    }

    /** The same ghost is pulled to the box when the bubble has one, so the test above is not an unclamped manager. */
    @Test
    void aGhostIsClampedToBoundsWhenTheBubbleHasThem() {
        var box = BubbleBounds.fromEntityPositions(List.of(new Point3f(10f, 10f, 10f), new Point3f(20f, 20f, 20f)), (byte) 10);
        var manager = managerWith(() -> box);

        var position = ghostPositionAfterUpdateAt(manager, new Point3f(500f, 600f, 700f));

        assertTrue(position.x < 500f && position.y < 600f && position.z < 700f,
                   "a ghost far outside the box is clamped toward it, got " + position);
    }

    @Test
    void theSupplierIsReadAtEachClampSoABubbleThatGainsBoundsClampsFromThen() {
        var box = new BubbleBounds[1];
        var manager = managerWith(() -> box[0]);
        assertEquals(new Point3f(500f, 500f, 500f), ghostPositionAfterUpdateAt(manager, new Point3f(500f, 500f, 500f)));

        box[0] = BubbleBounds.fromEntityPositions(List.of(new Point3f(10f, 10f, 10f)), (byte) 10);
        var id = new StringEntityID("ghost-1");
        assertTrue(manager.getGhostPosition(id, NOW).x < 500f, "once the bubble has bounds the ghost is clamped");
    }
}
