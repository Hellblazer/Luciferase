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
package com.hellblazer.luciferase.simulation.topology;

import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.TetreeBubbleGrid;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link BubbleRemoved#undo}: it re-adds a removed bubble, reports an undo of a bubble that is already
 * back as done, and reports false when the grid will not take the bubble (Luciferase-fy4fu).
 */
class GridOperationTest {

    private TetreeBubbleGrid grid;
    private EnhancedBubble   bubble;
    private com.hellblazer.luciferase.lucien.tetree.TetreeKey<?> key;

    @BeforeEach
    void setUp() {
        grid = new TetreeBubbleGrid((byte) 5);
        var t = new Tet(0, 0, 0, (byte) 0, (byte) 0).child(0).child(0);
        key = t.geometricSubdivide()[0].tmIndex();
        bubble = new EnhancedBubble(UUID.randomUUID(), (byte) 3, 10L);
        grid.addBubble(bubble, key);
    }

    @Test
    void undo_ofARemovedBubble_reAddsItAtItsKey() {
        grid.removeBubble(bubble.id());
        var removed = new BubbleRemoved(bubble.id(), bubble, key);

        assertTrue(removed.undo(grid));

        assertSame(bubble, grid.getBubbleById(bubble.id()));
        assertEquals(key, grid.getKeyForBubble(bubble.id()));
    }

    @Test
    void undo_ofABubbleThatIsAlreadyInTheGrid_isDoneAndChangesNothing() {
        var removed = new BubbleRemoved(bubble.id(), bubble, key);

        assertTrue(removed.undo(grid));

        assertSame(bubble, grid.getBubbleById(bubble.id()));
        assertEquals(1, grid.getBubbleCount());
    }

    @Test
    void undo_whenAnotherBubbleHoldsTheIdOrTheKey_reportsFalseAndLeavesTheGridAlone() {
        grid.removeBubble(bubble.id());
        var removed = new BubbleRemoved(bubble.id(), bubble, key);

        // a different bubble holds the key
        var other = new EnhancedBubble(UUID.randomUUID(), (byte) 3, 10L);
        grid.addBubble(other, key);
        assertFalse(removed.undo(grid), "the key is taken");
        assertSame(other, grid.getBubbleById(other.id()));
        assertNull(grid.getBubbleById(bubble.id()));

        // a different bubble object holds the id at that key
        grid.removeBubble(other.id());
        var sameId = new EnhancedBubble(bubble.id(), (byte) 3, 10L);
        grid.addBubble(sameId, key);
        assertFalse(removed.undo(grid), "another bubble is under the id: this one is not back");
        assertSame(sameId, grid.getBubbleById(bubble.id()));
        assertEquals(1, grid.getBubbleCount());
    }
}
