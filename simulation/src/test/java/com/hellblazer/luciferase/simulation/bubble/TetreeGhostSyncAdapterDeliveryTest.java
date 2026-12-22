/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase Simulation Framework.
 *
 * Licensed under AGPL v3.0. See LICENSE.
 */
package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostEntityHalo;
import com.hellblazer.luciferase.simulation.behavior.FlockingBehavior;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import com.hellblazer.luciferase.simulation.entity.StringEntityID;
import com.hellblazer.luciferase.simulation.ghost.GhostBoundarySync;
import com.hellblazer.luciferase.simulation.ghost.SimulationGhostEntity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * How {@link TetreeGhostSyncAdapter} stores what it receives, driven directly: arrival order, the TTL boundary, the
 * purge of ghosts of an entity the bubble owns, and the count of a batch that cannot be delivered. The counterpart of
 * {@code GridGhostOwnEntityTest} for the tetrahedral adapter.
 *
 * @author hal.hildebrand
 */
class TetreeGhostSyncAdapterDeliveryTest {

    private static final int TTL = GhostBoundarySync.GHOST_TTL_BUCKETS;

    private MultiBubbleSimulation simulation;
    private TetreeGhostSyncAdapter adapter;
    private List<EnhancedBubble> bubbles;

    @BeforeEach
    void setUp() {
        simulation = new MultiBubbleSimulation(4, (byte) 1, 20, new WorldBounds(0.0f, 100.0f),
                                               new FlockingBehavior(new Random(1)));
        adapter = simulation.ghostSyncAdapter();
        adapter.registerNewBubbles();  // the simulation registers its bubbles on its first tick
        bubbles = new ArrayList<>(simulation.getAllBubbles());
    }

    @AfterEach
    void tearDown() {
        simulation.close();
    }

    private static SimulationGhostEntity<StringEntityID, Object> ghost(String id, UUID source, long bucket, float x) {
        var position = new Point3f(x, 1f, 1f);
        var halo = new GhostEntityHalo<StringEntityID, Object>(new StringEntityID(id), new Object(), position,
                                                               new EntityBounds(position, 0.5f), "tree-0");
        return new SimulationGhostEntity<>(halo, source, bucket, 0L, 0L);
    }

    /**
     * The ghost of the later bucket stays, whichever order the two arrive in. After an A to B migration the old
     * home's re-send (an old bucket) and the new home's ghost (the current one) can both reach a third bubble, in the
     * order of unrelated maps; a plain put let the later arrival win.
     */
    @Test
    void testTheFresherGhostStaysInEitherArrivalOrder() {
        var origin = UUID.randomUUID();
        var stale = ghost("e", origin, 3L, 1f);
        var fresh = ghost("e", origin, 9L, 2f);
        var third = bubbles.get(0).id();
        var other = bubbles.get(1).id();

        assertTrue(adapter.receiveGhosts(third, List.of(stale)));
        assertTrue(adapter.receiveGhosts(third, List.of(fresh)));
        assertEquals(9L, adapter.getGhostsForBubble(third).get(0).bucket(), "stale then fresh");

        assertTrue(adapter.receiveGhosts(other, List.of(fresh)));
        assertTrue(adapter.receiveGhosts(other, List.of(stale)));
        assertEquals(9L, adapter.getGhostsForBubble(other).get(0).bucket(), "fresh then stale");
        assertEquals(2f, adapter.getGhostsForBubble(other).get(0).position().x, "and it is the fresh one's position");
    }

    /**
     * The oldest ghost that survives a bucket is TTL - 1 old; one of age TTL is removed. This is the rule of
     * {@code GridGhostSyncAdapter} (Luciferase-0frcy.96, asserted in {@code GridGhostOwnEntityTest}): the tetrahedral
     * adapter used a strict comparison and kept a ghost one bucket longer. Nothing needs them to differ: the
     * sender's heartbeat is due {@code TTL - 1} buckets after a send, which is the age the receiver keeps a ghost to.
     */
    @Test
    void testGhostSurvivesToAgeTtlMinusOneAndIsRemovedAtTtl() {
        adapter.receiveGhosts(bubbles.get(0).id(), List.of(ghost("e", UUID.randomUUID(), 0L, 1f)));

        adapter.onBucketComplete(TTL - 1);
        assertEquals(1, adapter.getTotalGhostCount(), "age " + (TTL - 1) + " survives");

        adapter.onBucketComplete(TTL);
        assertEquals(0, adapter.getTotalGhostCount(), "age " + TTL + " is removed");
    }

    /** A bubble holds no ghost of an entity it owns, even one that arrives after the entity did. */
    @Test
    void testGhostOfAnEntityTheBubbleOwnsIsDropped() {
        var bubble = bubbles.get(0);
        bubble.addEntity("owned", new Point3f(1f, 1f, 1f), null);
        adapter.receiveGhosts(bubble.id(), List.of(ghost("owned", UUID.randomUUID(), 5L, 1f),
                                                   ghost("elsewhere", UUID.randomUUID(), 5L, 1f)));
        assertEquals(2, adapter.getGhostsForBubble(bubble.id()).size());

        adapter.onBucketComplete(5);

        var left = adapter.getGhostsForBubble(bubble.id());
        assertEquals(1, left.size());
        assertEquals("elsewhere", left.get(0).entityId().toString());
    }

    /** A batch for a bubble with no ghost store is dropped, and counted. */
    @Test
    void testBatchForAnUnknownBubbleIsCounted() {
        var counters = simulation.getMetrics();

        assertFalse(adapter.receiveGhosts(UUID.randomUUID(), List.of(ghost("e", UUID.randomUUID(), 1L, 1f))));

        assertEquals(1, counters.getGhostSendFailures());
        assertTrue(adapter.receiveGhosts(bubbles.get(0).id(), List.of(ghost("e", UUID.randomUUID(), 1L, 1f))));
        assertEquals(1, counters.getGhostSendFailures(), "a delivered batch is not counted");
    }
}
