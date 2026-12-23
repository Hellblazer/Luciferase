/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase Simulation Framework.
 *
 * Licensed under AGPL v3.0. See LICENSE.
 */
package com.hellblazer.luciferase.simulation.distributed.grid;

import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostEntityHalo;
import com.hellblazer.luciferase.simulation.behavior.EntityBehavior;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.config.SimulationMetrics;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import com.hellblazer.luciferase.simulation.entity.StringEntityID;
import com.hellblazer.luciferase.simulation.ghost.GhostBoundarySync;
import com.hellblazer.luciferase.simulation.ghost.SimulationGhostEntity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The ghost layer of {@link GridGhostSyncAdapter} after a migration. The migration cases run through the simulation
 * (entities drift across cell boundaries and migrate by motion, see {@link GridSimulationMigrationTest}); the
 * delivery and expiry cases drive the adapter by hand, since they need two ghosts of one entity in a chosen order.
 *
 * @author hal.hildebrand
 */
class GridGhostOwnEntityTest {

    private static final int TTL = GhostBoundarySync.GHOST_TTL_BUCKETS;

    private GridConfiguration config;
    private BubbleGrid<EnhancedBubble> grid;
    private GridGhostSyncAdapter adapter;
    private EnhancedBubble source;
    private EnhancedBubble target;

    @BeforeEach
    void setUp() {
        config = GridConfiguration.DEFAULT_3X3;
        grid = GridBubbleFactory.createBubbles(config, (byte) 10, 16);
        adapter = new GridGhostSyncAdapter(config, grid);
        source = grid.getBubble(new BubbleCoordinate(0, 1));
        target = grid.getBubble(new BubbleCoordinate(1, 1));
    }

    private static final int ENTITIES = 90;
    private static final int TICKS = 200;

    private static EntityBehavior driftEast() {
        return new EntityBehavior() {
            @Override
            public Vector3f computeVelocity(String entityId, Point3f position, Vector3f velocity,
                                            EnhancedBubble bubble, float deltaTime) {
                return new Vector3f(40f, 0f, 0f);
            }

            @Override
            public float getAoiRadius() {
                return 10f;
            }

            @Override
            public float getMaxSpeed() {
                return 40f;
            }
        };
    }

    /**
     * Entities drift east, come near a boundary (a ghost in the neighbour) and cross it (a migration). On every tick
     * no bubble holds a ghost of an entity it owns. Before the fix the new home went on holding the ghost for up to
     * the TTL, so it listed the entity as real and as a ghost of itself at an older position; the sender kept its entry
     * and the adapter had no purge. Seen failing with the purge and the sender's drop both disabled.
     */
    @Test
    void testMigrationLeavesNoGhostOfTheEntityInItsNewBubble() {
        try (var sim = new GridMultiBubbleSimulation(config, ENTITIES, WorldBounds.DEFAULT, driftEast())) {
            int ghostTicks = 0;
            for (int t = 1; t <= TICKS; t++) {
                sim.tick();
                var snapshot = sim.getAllEntities();
                var owner = new java.util.HashMap<String, BubbleCoordinate>();
                snapshot.stream().filter(e -> !e.isGhost()).forEach(e -> owner.put(e.id(), e.bubbleCoord()));
                for (var e : snapshot) {
                    if (e.isGhost()) {
                        ghostTicks++;
                        assertNotEquals(owner.get(e.id()), e.bubbleCoord(),
                                        "tick " + t + ": " + e.bubbleCoord() + " holds a ghost of its own entity " + e.id());
                    }
                }
            }
            assertTrue(sim.getMigrationMetrics().getTotalMigrations() > 0, "entities migrated by motion");
            assertTrue(ghostTicks > 0, "ghosts existed");
        }
    }

    /** The simulation's clock stamps the ghosts its adapter makes (Luciferase-mt7hi). */
    @Test
    void testGhostsAreStampedByTheSimulationClock() {
        try (var sim = new GridMultiBubbleSimulation(config, ENTITIES, WorldBounds.DEFAULT, driftEast())) {
            sim.setClock(new TestClock(77_000));
            int ghosts = 0;
            for (int t = 1; t <= TICKS && ghosts == 0; t++) {
                sim.tick();
                for (int row = 0; row < config.rows(); row++) {
                    for (int col = 0; col < config.columns(); col++) {
                        var bubble = sim.getBubble(new BubbleCoordinate(row, col));
                        for (var ghost : sim.ghostSyncAdapter().getGhostsForBubble(bubble.id())) {
                            assertEquals(77_000L, ghost.timestamp(), "tick " + t + ": " + ghost.entityId());
                            ghosts++;
                        }
                    }
                }
            }
            assertTrue(ghosts > 0, "ghosts existed");
        }
    }

    /**
     * The old home stops tracking an entity it no longer holds, so it sends nothing more for it (no heartbeat): on
     * every tick, each bubble's sender tracks only entities that bubble holds. Seen failing with the sender's drop
     * disabled.
     */
    @Test
    void testOldHomeTracksNothingForTheEntityAfterTheMigration() {
        try (var sim = new GridMultiBubbleSimulation(config, ENTITIES, WorldBounds.DEFAULT, driftEast())) {
            int tracked = 0;
            for (int t = 1; t <= TICKS; t++) {
                sim.tick();
                for (int row = 0; row < config.rows(); row++) {
                    for (int col = 0; col < config.columns(); col++) {
                        var bubble = sim.getBubble(new BubbleCoordinate(row, col));
                        var sync = sim.ghostSyncAdapter().ghostSync(bubble.id());
                        for (var neighbour : sync.getTrackedNeighbors()) {
                            for (var entry : sync.getGhostsByNeighbor(neighbour)) {
                                tracked++;
                                assertTrue(bubble.hasEntity(entry.entityId().toString()),
                                           "tick " + t + ": (" + row + "," + col + ") still tracks "
                                           + entry.entityId() + ", an entity it no longer holds");
                            }
                        }
                    }
                }
            }
            assertTrue(sim.getMigrationMetrics().getTotalMigrations() > 0, "entities migrated by motion");
            assertTrue(tracked > 0, "the senders tracked entities");
        }
    }

    private static SimulationGhostEntity<StringEntityID, Object> ghost(String id, UUID source, long bucket, float x) {
        var position = new Point3f(x, 1f, 1f);
        var halo = new GhostEntityHalo<StringEntityID, Object>(new StringEntityID(id), new Object(), position,
                                                               new EntityBounds(position, 0.5f), "tree-0");
        return new SimulationGhostEntity<>(halo, source, bucket, 0L, 0L);
    }

    /** The ghost of the later bucket stays, whichever order the two arrive in. */
    @Test
    void testTheFresherGhostStaysInEitherArrivalOrder() {
        var origin = UUID.randomUUID();
        var stale = ghost("e", origin, 3L, 1f);
        var fresh = ghost("e", origin, 9L, 2f);

        assertTrue(adapter.receiveGhosts(target.id(), List.of(stale)));
        assertTrue(adapter.receiveGhosts(target.id(), List.of(fresh)));
        assertEquals(9L, adapter.getGhostsForBubble(target.id()).get(0).bucket(), "stale then fresh");

        assertTrue(adapter.receiveGhosts(source.id(), List.of(fresh)));
        assertTrue(adapter.receiveGhosts(source.id(), List.of(stale)));
        assertEquals(9L, adapter.getGhostsForBubble(source.id()).get(0).bucket(), "fresh then stale");
        assertEquals(2f, adapter.getGhostsForBubble(source.id()).get(0).position().x, "and it is the fresh one's position");
    }

    /** The oldest ghost that survives a bucket is TTL - 1 old; one of age TTL is removed (Luciferase-0frcy.96). */
    @Test
    void testGhostSurvivesToAgeTtlMinusOneAndIsRemovedAtTtl() {
        adapter.receiveGhosts(target.id(), List.of(ghost("e", UUID.randomUUID(), 0L, 1f)));

        adapter.onBucketComplete(TTL - 1);
        assertEquals(1, adapter.getTotalGhostCount(), "age " + (TTL - 1) + " survives");

        adapter.onBucketComplete(TTL);
        assertEquals(0, adapter.getTotalGhostCount(), "age " + TTL + " is removed");
    }

    /** A batch for a bubble with no ghost store is dropped, and counted. */
    @Test
    void testBatchForAnUnknownBubbleIsCounted() {
        var counters = new SimulationMetrics();
        adapter.setMetrics(counters);

        assertFalse(adapter.receiveGhosts(UUID.randomUUID(), List.of(ghost("e", UUID.randomUUID(), 1L, 1f))));

        assertEquals(1, counters.getGhostSendFailures());
        assertTrue(adapter.receiveGhosts(target.id(), List.of(ghost("e", UUID.randomUUID(), 1L, 1f))));
        assertEquals(1, counters.getGhostSendFailures(), "a delivered batch is not counted");
    }
}
