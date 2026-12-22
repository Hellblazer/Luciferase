/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase Simulation Framework.
 *
 * Licensed under AGPL v3.0. See LICENSE.
 */
package com.hellblazer.luciferase.simulation.ghost;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostEntityHalo;
import com.hellblazer.luciferase.simulation.bubble.ExternalBubbleTracker;
import com.hellblazer.luciferase.simulation.entity.StringEntityID;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link GhostBoundarySync#removeEntitiesIf}: an entity the sender drops is not sent again, not even as the heartbeat
 * an unchanged entry gets {@code GHOST_TTL_BUCKETS - 1} buckets after its last send.
 *
 * @author hal.hildebrand
 */
class GhostBoundarySyncRemoveEntitiesTest {

    private static GhostEntityHalo<StringEntityID, Object> halo(String id) {
        var position = new Point3f(1f, 1f, 1f);
        return new GhostEntityHalo<>(new StringEntityID(id), new Object(), position, new EntityBounds(position, 0.5f),
                                     "tree-0");
    }

    @Test
    void testDroppedEntityIsNotSentAgainButTheOthersAre() {
        var sent = new ArrayList<String>();
        var sync = new GhostBoundarySync<StringEntityID, Object>(
            new ExternalBubbleTracker(), new GhostLayerHealth(),
            (neighbour, batch) -> batch.forEach(g -> sent.add(g.entityId().toString())));
        var home = UUID.randomUUID();
        var neighbour = UUID.randomUUID();
        sync.addGhost(halo("stays"), home, neighbour, 0L);
        sync.addGhost(halo("leaves"), home, neighbour, 0L);
        sync.onBucketComplete(0L);
        assertEquals(List.of("stays", "leaves"), sent.stream().sorted(java.util.Comparator.reverseOrder()).toList());
        sent.clear();

        assertEquals(1, sync.removeEntitiesIf(id -> id.toString().equals("leaves")));

        // Unchanged entries are heartbeated when GHOST_TTL_BUCKETS - 1 buckets have passed since the send
        for (long bucket = 1; bucket <= GhostBoundarySync.GHOST_TTL_BUCKETS - 1; bucket++) {
            sync.onBucketComplete(bucket);
        }
        assertEquals(List.of("stays"), sent, "the heartbeat carries the entity that stays, and not the one dropped");
    }
}
