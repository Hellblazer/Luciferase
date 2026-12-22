/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase Simulation Framework.
 *
 * Licensed under AGPL v3.0. See LICENSE.
 */
package com.hellblazer.luciferase.simulation.distributed.grid;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostEntityHalo;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.config.SimulationMetrics;
import com.hellblazer.luciferase.simulation.entity.StringEntityID;
import com.hellblazer.luciferase.simulation.ghost.GhostBoundarySync;
import com.hellblazer.luciferase.simulation.ghost.SimulationGhostEntity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The ghost layer of {@link GridGhostSyncAdapter}, at the adapter and the migration, driven by hand.
 * <p>
 * The simulation cannot reach these states by motion: {@code GridMultiBubbleSimulation} clamps an entity to its own
 * cell on every update, so no entity gets the hysteresis distance past the boundary that
 * {@link MultiDirectionalMigration} needs (400 ticks of an entity drift along +x gave no migration). The migration
 * is real code that tests and callers drive, so the layer has to hold for it.
 *
 * @author hal.hildebrand
 */
class GridGhostOwnEntityTest {

    private static final int TTL = GhostBoundarySync.GHOST_TTL_BUCKETS;

    private GridConfiguration config;
    private BubbleGrid<EnhancedBubble> grid;
    private GridGhostSyncAdapter adapter;
    private MultiDirectionalMigration migration;
    private EnhancedBubble source;
    private EnhancedBubble target;
    private float boundaryY;

    @BeforeEach
    void setUp() {
        config = GridConfiguration.DEFAULT_3X3;
        grid = GridBubbleFactory.createBubbles(config, (byte) 10, 16);
        adapter = new GridGhostSyncAdapter(config, grid);
        migration = new MultiDirectionalMigration(config, grid, new ConcurrentHashMap<>());
        var sourceCoord = new BubbleCoordinate(0, 1);
        source = grid.getBubble(sourceCoord);
        target = grid.getBubble(new BubbleCoordinate(1, 1));
        boundaryY = config.cellMax(sourceCoord).y;
    }

    private void syncBucket(long bucket) {
        adapter.processBoundaryEntities(bucket);
        adapter.onBucketComplete(bucket);
    }

    private boolean holdsGhostOf(EnhancedBubble bubble, String id) {
        return adapter.getGhostsForBubble(bubble.id()).stream().anyMatch(g -> g.entityId().toString().equals(id));
    }

    /**
     * An entity near a boundary has a ghost in the neighbour. It then crosses and migrates into that neighbour. Before
     * the fix the neighbour went on holding the ghost, so for up to the TTL it listed the entity as real and as a ghost
     * of itself at an older position; the sender kept its entry and the adapter had no purge.
     */
    @Test
    void testMigrationLeavesNoGhostOfTheEntityInItsNewBubble() {
        source.addEntity("walker", new Point3f(150f, boundaryY - 1f, 50f), null);
        syncBucket(1);
        assertTrue(holdsGhostOf(target, "walker"), "the entity near the boundary has a ghost in the neighbour");

        source.updateEntityPosition("walker", new Point3f(150f, boundaryY + MultiDirectionalMigration.HYSTERESIS_DISTANCE + 0.1f, 50f));
        migration.checkMigrations(2);
        assertTrue(target.hasEntity("walker"), "the entity migrated");
        assertFalse(source.hasEntity("walker"));

        syncBucket(2);

        assertFalse(holdsGhostOf(target, "walker"), "the bubble that owns the entity holds no ghost of it");
        assertTrue(holdsGhostOf(source, "walker"), "the old bubble holds a ghost of it (it is near the boundary)");
    }

    /** The old home stops tracking an entity it no longer holds, so it sends nothing more for it (no heartbeat). */
    @Test
    void testOldHomeTracksNothingForTheEntityAfterTheMigration() {
        source.addEntity("walker", new Point3f(150f, boundaryY - 1f, 50f), null);
        syncBucket(1);
        var sync = adapter.ghostSync(source.id());
        assertEquals(1, sync.getGhostsByNeighbor(target.id()).size(), "the old home tracks the entity before");

        source.updateEntityPosition("walker", new Point3f(150f, boundaryY + MultiDirectionalMigration.HYSTERESIS_DISTANCE + 0.1f, 50f));
        migration.checkMigrations(2);
        syncBucket(2);

        for (var neighbour : sync.getTrackedNeighbors()) {
            assertEquals(List.of(), sync.getGhostsByNeighbor(neighbour).stream()
                                         .filter(g -> g.entityId().toString().equals("walker")).toList(),
                         "the old home still tracks the entity for " + neighbour);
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
