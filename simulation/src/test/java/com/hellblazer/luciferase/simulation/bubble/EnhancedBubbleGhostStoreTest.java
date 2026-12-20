/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble.EntityRecord;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.ghost.GhostBatch;
import com.hellblazer.luciferase.simulation.ghost.GhostRecord;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-024 step 3b (Luciferase-rfxk9.7): a bubble that takes ownership of an id drops its ghost of that id in the same
 * operation, and a snapshot of ghosts can never become a bubble's entity box.
 */
@Timeout(60)
class EnhancedBubbleGhostStoreTest {

    private static EnhancedBubble bubble() {
        return new EnhancedBubble(UUID.randomUUID(), (byte) 10, 100L);
    }

    private static void holdGhosts(EnhancedBubble bubble, String... ids) {
        var ghosts = new ArrayList<GhostRecord>();
        for (var id : ids) {
            ghosts.add(new GhostRecord(id, new Point3f(5, 5, 5), new Vector3f(), EntityType.PREY));
        }
        bubble.ghostStore().accept(new GhostBatch(new Tet(0, 0, 0, (byte) 12, (byte) 0).tmIndex(), 1L, ghosts));
    }

    @Test
    void putRecordDropsTheGhostOfTheIdItTakes() {
        try (var bubble = bubble()) {
            holdGhosts(bubble, "x", "y");
            bubble.putRecord(new EntityRecord("x", new Point3f(1, 1, 1), EntityType.PREY, 0L, new Vector3f(), EntityType.PREY, 42f));
            assertFalse(bubble.ghostStore().holds("x"), "the ghost of an id the bubble now owns is gone");
            assertTrue(bubble.ghostStore().holds("y"), "a ghost of another id stays");
            assertTrue(bubble.getEntities().contains("x"));
        }
    }

    @Test
    void addEntityDropsTheGhostOfTheIdItTakes() {
        try (var bubble = bubble()) {
            holdGhosts(bubble, "x");
            bubble.addEntity("x", new Point3f(1, 1, 1), EntityType.PREY);
            assertFalse(bubble.ghostStore().holds("x"));
        }
    }

    /** A refused take is not a take: the ghost of the refused id is still held (it is dropped only by a put that succeeds). */
    @Test
    void aRefusedPutRecordLeavesTheGhostOfTheRefusedIdAlone() {
        try (var bubble = bubble()) {
            bubble.putRecord(new EntityRecord("x", new Point3f(1, 1, 1), EntityType.PREY, 0L, new Vector3f(), EntityType.PREY, 42f));
            // The bubble owns x and, as only a duplicate-id state does, holds a ghost of x and of y.
            holdGhosts(bubble, "x", "y");
            assertThrows(IllegalStateException.class, () -> bubble.putRecord(
                new EntityRecord("x", new Point3f(2, 2, 2), EntityType.PREY, 0L, new Vector3f(), EntityType.PREY, 42f)));
            assertTrue(bubble.ghostStore().holds("x"), "the refused put did not take x, so it did not drop the ghost of x");
            assertTrue(bubble.ghostStore().holds("y"));
        }
    }

    /** The ghost snapshot has no owner id, so the bubble refuses it and its entity box is what it was. */
    @Test
    void aSnapshotOfGhostsIsRefusedAndTheEntityBoxIsUnchanged() {
        try (var bubble = bubble()) {
            var own = new EntityRecord("x", new Point3f(1, 1, 1), EntityType.PREY, 0L, new Vector3f(), EntityType.PREY, 42f);
            bubble.putRecord(own);
            bubble.recordSnapshot(BubbleSnapshot.forBubble(bubble.id(), bubble.getAllEntityRecords(), 45f));
            var box = bubble.entityBox();
            assertFalse(box.empty());

            var ghostRecords = new ArrayList<EntityRecord>(List.of(
                new EntityRecord("g", new Point3f(300, 300, 300), EntityType.PREY, 0L, new Vector3f(), EntityType.PREY, 0f)));
            for (var ghostSnapshot : List.of(BubbleSnapshot.ofOwned(new ArrayList<>(ghostRecords), 45f),
                                             BubbleSnapshot.of(ghostRecords, 45f))) {
                assertThrows(IllegalArgumentException.class, () -> bubble.recordSnapshot(ghostSnapshot));
                assertSame(box, bubble.entityBox(), "the box is unchanged");
            }
        }
    }
}
