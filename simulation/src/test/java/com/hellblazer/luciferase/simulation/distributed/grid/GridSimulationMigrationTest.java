/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase Simulation Framework.
 *
 * Licensed under AGPL v3.0. See LICENSE.
 */
package com.hellblazer.luciferase.simulation.distributed.grid;

import com.hellblazer.luciferase.simulation.behavior.EntityBehavior;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Migration in {@link GridMultiBubbleSimulation} by motion alone: every entity moves at a steady velocity, the
 * simulation ticks, and the entities that cross a cell boundary change bubble.
 * <p>
 * {@code updateBubbleEntities} used to clamp an entity's XY to its own cell on every update (a Phase 5B choice
 * written before {@link MultiDirectionalMigration} existed, which the migration commit never revisited). No entity
 * could get the {@link MultiDirectionalMigration#HYSTERESIS_DISTANCE} past the boundary that moves it, so the grid
 * simulation migrated nothing in 400 ticks of drift, and the load tests that assert on migrations carried an
 * {@code || totalMigrations == 0} escape (now removed: they require migrations). The clamp now widens the cell by
 * {@link GridMultiBubbleSimulation#CELL_OVERSHOOT_LIMIT} and stops at the grid's outer edge.
 *
 * @author hal.hildebrand
 */
class GridSimulationMigrationTest {

    private static final int ENTITIES = 90;
    private static final int TICKS = 300;
    private static final float SPEED = 40f;

    /** Which way the whole population drifts. */
    enum Drift {
        EAST(SPEED, 0f), WEST(-SPEED, 0f), NORTH(0f, SPEED), SOUTH(0f, -SPEED), NORTH_EAST(SPEED, SPEED);

        final float vx;
        final float vy;

        Drift(float vx, float vy) {
            this.vx = vx;
            this.vy = vy;
        }
    }

    private static EntityBehavior steady(Drift drift) {
        return new EntityBehavior() {
            @Override
            public Vector3f computeVelocity(String entityId, Point3f position, Vector3f velocity,
                                            EnhancedBubble bubble, float deltaTime) {
                return new Vector3f(drift.vx, drift.vy, 0f);
            }

            @Override
            public float getAoiRadius() {
                return 10f;
            }

            @Override
            public float getMaxSpeed() {
                return SPEED;
            }
        };
    }

    /**
     * Entities moving steadily across cell boundaries migrate; the count is conserved on every tick; no entity is in
     * two bubbles; every entity is held by the bubble whose cell (widened by the overshoot limit) contains it; and
     * nothing leaves the grid. Seen failing with the cell clamp restored ({@code CELL_OVERSHOOT_LIMIT = 0}): no
     * migration.
     */
    @ParameterizedTest
    @EnumSource(Drift.class)
    void testEntitiesMovingAcrossACellBoundaryMigrate(Drift drift) {
        var config = GridConfiguration.DEFAULT_3X3;
        float limit = GridMultiBubbleSimulation.CELL_OVERSHOOT_LIMIT;
        try (var sim = new GridMultiBubbleSimulation(config, ENTITIES, WorldBounds.DEFAULT, steady(drift))) {
            var startCell = new HashMap<String, BubbleCoordinate>();
            for (var e : sim.getRealEntities()) {
                startCell.put(e.id(), e.bubbleCoord());
            }
            assertEquals(ENTITIES, startCell.size());

            for (int t = 1; t <= TICKS; t++) {
                sim.tick();
                var real = sim.getRealEntities();
                assertEquals(ENTITIES, real.size(), "tick " + t + ": the entity count is conserved");
                var seen = new HashSet<String>();
                for (var e : real) {
                    assertTrue(seen.add(e.id()), "tick " + t + ": " + e.id() + " is in two bubbles");
                    var cellMin = config.cellMin(e.bubbleCoord());
                    var cellMax = config.cellMax(e.bubbleCoord());
                    var p = e.position();
                    assertTrue(p.x >= cellMin.x - limit - 1e-3f && p.x <= cellMax.x + limit + 1e-3f
                               && p.y >= cellMin.y - limit - 1e-3f && p.y <= cellMax.y + limit + 1e-3f,
                               "tick " + t + ": " + e.id() + " at " + p + " is held by " + e.bubbleCoord()
                               + ", too far from its cell");
                    assertTrue(p.x >= 0f && p.x <= config.totalWidth() && p.y >= 0f && p.y <= config.totalHeight(),
                               "tick " + t + ": " + e.id() + " left the grid at " + p);
                }
            }

            var migrations = sim.getMigrationMetrics();
            assertTrue(migrations.getTotalMigrations() > 0, "entities that cross a cell boundary migrate");
            assertEquals(0, migrations.getFailureCount(), "no migration fails");
            assertTrue(sim.getMigrationMetrics().getTotalMigrations() >= ENTITIES / 3,
                       "a third of the entities start in a cell with a neighbour ahead of them, and every one of "
                       + "them must cross: " + migrations.getTotalMigrations());

            // Who moved: an entity that drifted a whole cell ahead of its start must have changed bubble
            int moved = 0;
            for (var e : sim.getRealEntities()) {
                if (!e.bubbleCoord().equals(startCell.get(e.id()))) {
                    moved++;
                }
            }
            assertTrue(moved > 0, "some entity ends in another bubble than it started in");
        }
    }

    /**
     * The grid's outer edge still stops an entity: drifting east for long enough pins every entity of the last column
     * at the grid's east edge, and none goes past it.
     */
    @Test
    void testTheGridEdgeStillClamps() {
        var config = GridConfiguration.DEFAULT_3X3;
        try (var sim = new GridMultiBubbleSimulation(config, ENTITIES, WorldBounds.DEFAULT, steady(Drift.EAST))) {
            // 3 cells of 100 at 0.64 per tick: 470 ticks takes the westmost entity past the east edge
            for (int t = 0; t < 600; t++) {
                sim.tick();
            }
            float eastEdge = config.totalWidth();
            int atEdge = 0;
            for (var e : sim.getRealEntities()) {
                assertTrue(e.position().x <= eastEdge, e.id() + " is past the east edge: " + e.position());
                if (e.position().x == eastEdge) {
                    atEdge++;
                }
                assertEquals(config.columns() - 1, e.bubbleCoord().column(),
                             e.id() + " has drifted east for 600 ticks and is held by " + e.bubbleCoord());
            }
            assertEquals(ENTITIES, atEdge, "every entity is pinned at the east edge");
        }
    }
}
