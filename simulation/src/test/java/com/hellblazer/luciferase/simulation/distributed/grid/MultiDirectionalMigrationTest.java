/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.distributed.grid;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Test suite for multi-directional entity migration.
 * <p>
 * Tests:
 * - Migration in all 8 directions (N, S, E, W, NE, NW, SE, SW)
 * - Hysteresis (2.0f distance past boundary required)
 * - Cooldown (30 ticks between migrations)
 * - Diagonal tie-breaking (largest overshoot wins, X-axis breaks ties)
 * - Rollback on failure
 * - 100% entity retention over 1000+ ticks
 * - Per-direction metrics
 *
 * @author hal.hildebrand
 */
class MultiDirectionalMigrationTest {

    private GridConfiguration gridConfig;
    private BubbleGrid<EnhancedBubble> bubbleGrid;
    private Map<String, Vector3f> velocities;
    private MultiDirectionalMigration migration;

    @BeforeEach
    void setUp() {
        // Use 3x3 grid for comprehensive testing (corner, edge, interior cells)
        gridConfig = GridConfiguration.DEFAULT_3X3;
        bubbleGrid = GridBubbleFactory.createBubbles(gridConfig, (byte) 10, 16);
        velocities = new ConcurrentHashMap<>();
        migration = new MultiDirectionalMigration(gridConfig, bubbleGrid, velocities);
    }

    @AfterEach
    void tearDown() {
        velocities.clear();
    }

    // ========== Record fidelity (Luciferase-zzhsv) ==========

    @Test
    void testMigrationKeepsVelocityTypeSensingRadiusAndAddedBucket() {
        var sourceCoord = new BubbleCoordinate(0, 1);
        var sourceBubble = bubbleGrid.getBubble(sourceCoord);
        float boundaryY = gridConfig.cellMax(sourceCoord).y;
        var position = new Point3f(150f, boundaryY + MultiDirectionalMigration.HYSTERESIS_DISTANCE + 0.1f, 50f);
        var record = new EnhancedBubble.EntityRecord("predator-1", position, "payload", 1234L,
                                                     new Vector3f(0.5f, 1f, -0.25f),
                                                     com.hellblazer.luciferase.simulation.entity.EntityType.PREDATOR,
                                                     12.5f);
        sourceBubble.putRecord(record);
        velocities.put("predator-1", new Vector3f(0f, 1f, 0f));

        migration.checkMigrations(1);

        var targetBubble = bubbleGrid.getBubble(new BubbleCoordinate(1, 1));
        assertNull(sourceBubble.takeRecord("predator-1"), "the source no longer holds the entity");
        var moved = targetBubble.takeRecord("predator-1");
        assertNotNull(moved, "the target holds the entity");
        assertEquals(record.position(), moved.position());
        assertEquals("payload", moved.content());
        assertEquals(1234L, moved.addedBucket(), "the time the entity was added is kept");
        assertEquals(new Vector3f(0.5f, 1f, -0.25f), moved.velocity(), "velocity is kept");
        assertEquals(com.hellblazer.luciferase.simulation.entity.EntityType.PREDATOR, moved.type(), "type is kept");
        assertEquals(12.5f, moved.sensingRadius(), "sensing radius is kept");
        assertEquals(new Vector3f(0f, 1f, 0f), velocities.get("predator-1"), "the velocity map still has the entity");
    }

    @Test
    void testTargetHoldingTheIdLeavesTheSourceRecordWhole() {
        var sourceCoord = new BubbleCoordinate(0, 1);
        var sourceBubble = bubbleGrid.getBubble(sourceCoord);
        float boundaryY = gridConfig.cellMax(sourceCoord).y;
        var position = new Point3f(150f, boundaryY + MultiDirectionalMigration.HYSTERESIS_DISTANCE + 0.1f, 50f);
        var record = new EnhancedBubble.EntityRecord("prey-1", position, "payload", 7L, new Vector3f(1f, 2f, 3f),
                                                     com.hellblazer.luciferase.simulation.entity.EntityType.PREY, 3f);
        sourceBubble.putRecord(record);
        // The target already holds the id: the migration is refused and the source keeps the whole record.
        var targetBubble = bubbleGrid.getBubble(new BubbleCoordinate(1, 1));
        targetBubble.addEntity("prey-1", new Point3f(150f, 150f, 50f), null);

        migration.checkMigrations(1);

        var kept = sourceBubble.takeRecord("prey-1");
        assertNotNull(kept, "the source still holds the entity");
        assertEquals(new Vector3f(1f, 2f, 3f), kept.velocity());
        assertEquals(3f, kept.sensingRadius());
        assertEquals(7L, kept.addedBucket());
    }

    /**
     * A failure after the target took the record puts the whole record back into the source: velocity, type, sensing
     * radius and added time as they were, and the target holds nothing (Luciferase-zzhsv).
     */
    @Test
    void testRollbackPutsTheWholeRecordBackIntoTheSource() {
        var throwing = new ConcurrentHashMap<String, Vector3f>() {
            @Override
            public Vector3f put(String key, Vector3f value) {
                throw new IllegalStateException("injected velocity map failure");
            }
        };
        var failing = new MultiDirectionalMigration(gridConfig, bubbleGrid, throwing);
        var sourceCoord = new BubbleCoordinate(0, 1);
        var sourceBubble = bubbleGrid.getBubble(sourceCoord);
        float boundaryY = gridConfig.cellMax(sourceCoord).y;
        var position = new Point3f(150f, boundaryY + MultiDirectionalMigration.HYSTERESIS_DISTANCE + 0.1f, 50f);
        var record = new EnhancedBubble.EntityRecord("predator-2", position, "payload", 99L,
                                                     new Vector3f(0.5f, 1f, -0.25f),
                                                     com.hellblazer.luciferase.simulation.entity.EntityType.PREDATOR,
                                                     12.5f);
        sourceBubble.putRecord(record);
        // putIfAbsent does not go through the overridden put(); the migration's put() then throws
        throwing.putIfAbsent("predator-2", new Vector3f(0f, 1f, 0f));
        var targetBubble = bubbleGrid.getBubble(new BubbleCoordinate(1, 1));

        failing.checkMigrations(1);

        var back = sourceBubble.takeRecord("predator-2");
        assertNotNull(back, "the entity is back in the source");
        assertEquals(record, back, "the whole record is back: velocity, type, radius and added time");
        assertNull(targetBubble.takeRecord("predator-2"), "the target holds nothing");
    }

    // ========== A record that cannot be put back is declared lost (round 4) ==========

    /** A bubble whose puts and takes can be made to fail, to drive the double faults. */
    private static final class FaultyBubble extends EnhancedBubble {
        volatile boolean failPuts;
        volatile boolean failTakes;

        FaultyBubble(java.util.UUID id) {
            super(id, (byte) 10, 16);
        }

        @Override
        public void putRecord(EntityRecord record) {
            if (failPuts) {
                throw new IllegalStateException("injected put failure in " + id());
            }
            super.putRecord(record);
        }

        @Override
        public EntityRecord takeRecord(String entityId) {
            if (failTakes) {
                throw new IllegalStateException("injected take failure in " + id());
            }
            return super.takeRecord(entityId);
        }
    }

    private static final String LOST = "lost-prey";

    private FaultyBubble install(BubbleCoordinate coord) {
        var faulty = new FaultyBubble(java.util.UUID.randomUUID());
        bubbleGrid.setBubble(coord, faulty);
        return faulty;
    }

    /** An entity just past the north boundary of (0,1), so it migrates to (1,1). */
    private EnhancedBubble.EntityRecord northBoundRecord(BubbleCoordinate sourceCoord) {
        float boundaryY = gridConfig.cellMax(sourceCoord).y;
        var position = new Point3f(150f, boundaryY + MultiDirectionalMigration.HYSTERESIS_DISTANCE + 0.1f, 50f);
        return new EnhancedBubble.EntityRecord(LOST, position, "payload", 5L, new Vector3f(0.5f, 1f, 0f),
                                               com.hellblazer.luciferase.simulation.entity.EntityType.PREY, 4f);
    }

    private ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> captureErrors() {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(MultiDirectionalMigration.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        return appender;
    }

    private void release(ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender) {
        ((ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(MultiDirectionalMigration.class))
        .detachAppender(appender);
    }

    /** The target refuses the record and so does the source: no bubble holds it. */
    @Test
    void aRefusedMoveWhoseRestoreIsRefusedTooLosesTheEntityAndSaysSo() {
        var sourceCoord = new BubbleCoordinate(0, 1);
        var source = install(sourceCoord);
        var target = install(new BubbleCoordinate(1, 1));
        var record = northBoundRecord(sourceCoord);
        source.putRecord(record);
        velocities.put(LOST, new Vector3f(0f, 1f, 0f));
        source.failPuts = true;
        target.failPuts = true;
        var errors = captureErrors();
        try {
            var result = migration.checkMigrations(1);

            assertEquals(java.util.List.of(LOST), result.lostEntities(), "the pass reports the lost id");
            assertEquals(java.util.List.of(LOST), migration.getLostEntities());
            assertEquals(1, result.failed());
            assertEquals(0, result.migrated());
            assertFalse(source.getEntities().contains(LOST), "the source does not hold it");
            assertFalse(target.getEntities().contains(LOST), "the target does not hold it");
            assertFalse(velocities.containsKey(LOST), "the velocity entry is gone: the books agree with the bubbles");
            assertTrue(errors.list.stream().anyMatch(e -> e.getLevel() == ch.qos.logback.classic.Level.ERROR
                                                          && e.getFormattedMessage().contains("declared LOST")
                                                          && e.getFormattedMessage().contains("record=")
                                                          && e.getFormattedMessage().contains(LOST)
                                                          && e.getFormattedMessage().contains("payload")),
                       "the whole record is logged at error: " + errors.list);

            // The cooldown entry goes with the entity too. A failed pass never leaves one (the cooldown is set last),
            // so seed one and declare the entity lost again: delete the remove in declareLost and this fails.
            @SuppressWarnings("unchecked")
            var cooldowns = (java.util.Map<String, Long>) cooldownMap(migration);
            cooldowns.put(LOST, 1_000L);
            migration.declareLost(record, "second declaration, to see the cooldown entry dropped");
            assertFalse(cooldowns.containsKey(LOST), "the cooldown entry is dropped with the entity");
        } finally {
            release(errors);
        }
    }

    private static Object cooldownMap(MultiDirectionalMigration migration) {
        try {
            var field = MultiDirectionalMigration.class.getDeclaredField("migrationCooldowns");
            field.setAccessible(true);
            return field.get(migration);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    /** A failure after the target took the record: the rollback takes it out of the target, the source refuses it. */
    @Test
    void aRollbackThatTheSourceRefusesLosesTheEntityAndSaysSo() {
        var throwing = new ConcurrentHashMap<String, Vector3f>() {
            @Override
            public Vector3f put(String key, Vector3f value) {
                throw new IllegalStateException("injected velocity map failure");
            }
        };
        var failing = new MultiDirectionalMigration(gridConfig, bubbleGrid, throwing);
        var sourceCoord = new BubbleCoordinate(0, 1);
        var source = install(sourceCoord);
        var target = install(new BubbleCoordinate(1, 1));
        source.putRecord(northBoundRecord(sourceCoord));
        throwing.putIfAbsent(LOST, new Vector3f(0f, 1f, 0f));
        source.failPuts = true;  // the rollback's put back into the source is refused

        var result = failing.checkMigrations(1);

        assertEquals(java.util.List.of(LOST), result.lostEntities());
        assertFalse(source.getEntities().contains(LOST));
        assertFalse(target.getEntities().contains(LOST), "the rollback took it out of the target");
        assertFalse(throwing.containsKey(LOST), "the velocity entry is gone");
        assertEquals(java.util.List.of(LOST), failing.getLostEntities());
    }

    /** The rollback cannot take the record out of the target: it stays there and is not lost. */
    @Test
    void aRollbackThatCannotTakeFromTheTargetLeavesTheEntityInTheTargetNotLost() {
        var throwing = new ConcurrentHashMap<String, Vector3f>() {
            @Override
            public Vector3f put(String key, Vector3f value) {
                throw new IllegalStateException("injected velocity map failure");
            }
        };
        var failing = new MultiDirectionalMigration(gridConfig, bubbleGrid, throwing);
        var sourceCoord = new BubbleCoordinate(0, 1);
        var source = install(sourceCoord);
        var target = install(new BubbleCoordinate(1, 1));
        source.putRecord(northBoundRecord(sourceCoord));
        throwing.putIfAbsent(LOST, new Vector3f(0f, 1f, 0f));
        target.failTakes = true;

        var result = failing.checkMigrations(1);

        assertTrue(result.lostEntities().isEmpty(), "a bubble holds it: nothing is lost");
        assertTrue(target.getEntities().contains(LOST), "the entity stays in the target");
        assertFalse(source.getEntities().contains(LOST));
        assertTrue(failing.getLostEntities().isEmpty());
        assertTrue(throwing.containsKey(LOST), "its velocity entry stays");
    }

    // ========== Swallowed failures are counted in SimulationMetrics (once each) ==========

    private MultiDirectionalMigration counting(com.hellblazer.luciferase.simulation.config.SimulationMetrics counters) {
        var counting = new MultiDirectionalMigration(gridConfig, bubbleGrid, velocities);
        counting.setSimulationMetrics(counters);
        return counting;
    }

    /** The take from the source throws: one migration failure, no rollback (nothing was moved). */
    @Test
    void aFailedTakeFromTheSourceIsCountedOnce() {
        var counters = new com.hellblazer.luciferase.simulation.config.SimulationMetrics();
        var sourceCoord = new BubbleCoordinate(0, 1);
        var source = install(sourceCoord);
        source.putRecord(northBoundRecord(sourceCoord));
        source.failTakes = true;

        var result = counting(counters).checkMigrations(1);

        assertEquals(1, result.failed());
        assertEquals(1, counters.getMigrationFailures());
        assertEquals(0, counters.getMigrationRollbackFailures());
    }

    /** The target refuses the record and so does the source: one migration failure and one failed restore. */
    @Test
    void aRefusedMoveWhoseRestoreIsRefusedIsCountedAsOneFailureAndOneRollbackFailure() {
        var counters = new com.hellblazer.luciferase.simulation.config.SimulationMetrics();
        var sourceCoord = new BubbleCoordinate(0, 1);
        var source = install(sourceCoord);
        var target = install(new BubbleCoordinate(1, 1));
        source.putRecord(northBoundRecord(sourceCoord));
        source.failPuts = true;
        target.failPuts = true;

        counting(counters).checkMigrations(1);

        assertEquals(1, counters.getMigrationFailures());
        assertEquals(1, counters.getMigrationRollbackFailures());
    }

    /** A refused move whose restore works is a migration failure and no rollback failure. */
    @Test
    void aRefusedMoveThatIsRestoredIsCountedAsOneFailureOnly() {
        var counters = new com.hellblazer.luciferase.simulation.config.SimulationMetrics();
        var sourceCoord = new BubbleCoordinate(0, 1);
        var source = install(sourceCoord);
        var target = install(new BubbleCoordinate(1, 1));
        source.putRecord(northBoundRecord(sourceCoord));
        target.failPuts = true;

        counting(counters).checkMigrations(1);

        assertEquals(1, counters.getMigrationFailures());
        assertEquals(0, counters.getMigrationRollbackFailures());
        assertTrue(source.getEntities().contains(LOST), "the entity is back in the source");
    }

    /** A failure after the target took the record, and the source refuses the rollback: failure plus rollback failure. */
    @Test
    void aFailureAfterTheTargetTookItWhoseRollbackIsRefusedIsCountedTwice() {
        var counters = new com.hellblazer.luciferase.simulation.config.SimulationMetrics();
        var throwing = new ConcurrentHashMap<String, Vector3f>() {
            @Override
            public Vector3f put(String key, Vector3f value) {
                throw new IllegalStateException("injected velocity map failure");
            }
        };
        var failing = new MultiDirectionalMigration(gridConfig, bubbleGrid, throwing);
        failing.setSimulationMetrics(counters);
        var sourceCoord = new BubbleCoordinate(0, 1);
        var source = install(sourceCoord);
        install(new BubbleCoordinate(1, 1));
        source.putRecord(northBoundRecord(sourceCoord));
        throwing.putIfAbsent(LOST, new Vector3f(0f, 1f, 0f));
        source.failPuts = true;

        failing.checkMigrations(1);

        assertEquals(1, counters.getMigrationFailures());
        assertEquals(1, counters.getMigrationRollbackFailures());
    }

    /** The rollback cannot take the record out of the target: failure plus rollback failure. */
    @Test
    void aRollbackThatCannotTakeFromTheTargetIsCountedAsARollbackFailure() {
        var counters = new com.hellblazer.luciferase.simulation.config.SimulationMetrics();
        var throwing = new ConcurrentHashMap<String, Vector3f>() {
            @Override
            public Vector3f put(String key, Vector3f value) {
                throw new IllegalStateException("injected velocity map failure");
            }
        };
        var failing = new MultiDirectionalMigration(gridConfig, bubbleGrid, throwing);
        failing.setSimulationMetrics(counters);
        var sourceCoord = new BubbleCoordinate(0, 1);
        var source = install(sourceCoord);
        var target = install(new BubbleCoordinate(1, 1));
        source.putRecord(northBoundRecord(sourceCoord));
        throwing.putIfAbsent(LOST, new Vector3f(0f, 1f, 0f));
        target.failTakes = true;

        failing.checkMigrations(1);

        assertEquals(1, counters.getMigrationFailures());
        assertEquals(1, counters.getMigrationRollbackFailures());
    }

    /** Declaring an entity lost drops its velocity entry; when that throws it is counted as a rollback failure. */
    @Test
    void aVelocityEntryThatCannotBeDroppedForALostEntityIsCounted() {
        var counters = new com.hellblazer.luciferase.simulation.config.SimulationMetrics();
        var stubborn = new ConcurrentHashMap<String, Vector3f>() {
            @Override
            public Vector3f remove(Object key) {
                throw new IllegalStateException("injected remove failure");
            }
        };
        var failing = new MultiDirectionalMigration(gridConfig, bubbleGrid, stubborn);
        failing.setSimulationMetrics(counters);

        failing.declareLost(northBoundRecord(new BubbleCoordinate(0, 1)), "a test");

        assertEquals(0, counters.getMigrationFailures());
        assertEquals(1, counters.getMigrationRollbackFailures());
    }

    /** A pass with no failure counts nothing, and a migration with no counters set still runs. */
    @Test
    void aSuccessfulPassCountsNothing() {
        var counters = new com.hellblazer.luciferase.simulation.config.SimulationMetrics();
        var sourceCoord = new BubbleCoordinate(0, 1);
        bubbleGrid.getBubble(sourceCoord).putRecord(northBoundRecord(sourceCoord));

        var result = counting(counters).checkMigrations(1);

        assertEquals(1, result.migrated());
        assertEquals(0, counters.getMigrationFailures());
        assertEquals(0, counters.getMigrationRollbackFailures());
    }

    // ========== Cardinal Direction Tests ==========

    @Test
    void testMigrationNorth() {
        // Entity in bubble (0,1) migrating north to (1,1)
        var sourceCoord = new BubbleCoordinate(0, 1);
        var sourceBubble = bubbleGrid.getBubble(sourceCoord);

        // Position just past north boundary (Y = cellHeight + hysteresis)
        // Bubble (0,1) has X=[100,200], Y=[0,100]
        float boundaryY = gridConfig.cellMax(sourceCoord).y;
        var position = new Point3f(150f, boundaryY + MultiDirectionalMigration.HYSTERESIS_DISTANCE + 0.1f, 50f);

        sourceBubble.addEntity("entity1", position, null);
        velocities.put("entity1", new Vector3f(0f, 1f, 0f));

        // Execute migration
        migration.checkMigrations(1);

        // Verify entity moved to target bubble
        var targetCoord = new BubbleCoordinate(1, 1);
        var targetBubble = bubbleGrid.getBubble(targetCoord);

        assertFalse(sourceBubble.getEntities().contains("entity1"), "Entity should be removed from source");
        assertTrue(targetBubble.getEntities().contains("entity1"), "Entity should be added to target");

        // Verify metrics
        assertEquals(1, migration.getMetrics().getMigrationCount(MigrationDirection.NORTH));
        assertEquals(1, migration.getMetrics().getTotalMigrations());
    }

    @Test
    void testMigrationSouth() {
        // Entity in bubble (1,1) migrating south to (0,1)
        var sourceCoord = new BubbleCoordinate(1, 1);
        var sourceBubble = bubbleGrid.getBubble(sourceCoord);

        // Position just past south boundary
        float boundaryY = gridConfig.cellMin(sourceCoord).y;
        var position = new Point3f(150f, boundaryY - MultiDirectionalMigration.HYSTERESIS_DISTANCE - 0.1f, 50f);

        sourceBubble.addEntity("entity1", position, null);
        velocities.put("entity1", new Vector3f(0f, -1f, 0f));

        migration.checkMigrations(1);

        var targetCoord = new BubbleCoordinate(0, 1);
        var targetBubble = bubbleGrid.getBubble(targetCoord);

        assertFalse(sourceBubble.getEntities().contains("entity1"));
        assertTrue(targetBubble.getEntities().contains("entity1"));
        assertEquals(1, migration.getMetrics().getMigrationCount(MigrationDirection.SOUTH));
    }

    @Test
    void testMigrationEast() {
        // Entity in bubble (1,1) migrating east to (1,2)
        var sourceCoord = new BubbleCoordinate(1, 1);
        var sourceBubble = bubbleGrid.getBubble(sourceCoord);

        // Position just past east boundary
        float boundaryX = gridConfig.cellMax(sourceCoord).x;
        var position = new Point3f(boundaryX + MultiDirectionalMigration.HYSTERESIS_DISTANCE + 0.1f, 150f, 50f);

        sourceBubble.addEntity("entity1", position, null);
        velocities.put("entity1", new Vector3f(1f, 0f, 0f));

        migration.checkMigrations(1);

        var targetCoord = new BubbleCoordinate(1, 2);
        var targetBubble = bubbleGrid.getBubble(targetCoord);

        assertFalse(sourceBubble.getEntities().contains("entity1"));
        assertTrue(targetBubble.getEntities().contains("entity1"));
        assertEquals(1, migration.getMetrics().getMigrationCount(MigrationDirection.EAST));
    }

    @Test
    void testMigrationWest() {
        // Entity in bubble (1,1) migrating west to (1,0)
        var sourceCoord = new BubbleCoordinate(1, 1);
        var sourceBubble = bubbleGrid.getBubble(sourceCoord);

        // Position just past west boundary
        float boundaryX = gridConfig.cellMin(sourceCoord).x;
        var position = new Point3f(boundaryX - MultiDirectionalMigration.HYSTERESIS_DISTANCE - 0.1f, 150f, 50f);

        sourceBubble.addEntity("entity1", position, null);
        velocities.put("entity1", new Vector3f(-1f, 0f, 0f));

        migration.checkMigrations(1);

        var targetCoord = new BubbleCoordinate(1, 0);
        var targetBubble = bubbleGrid.getBubble(targetCoord);

        assertFalse(sourceBubble.getEntities().contains("entity1"));
        assertTrue(targetBubble.getEntities().contains("entity1"));
        assertEquals(1, migration.getMetrics().getMigrationCount(MigrationDirection.WEST));
    }

    // ========== Diagonal Direction Tests ==========

    @Test
    void testMigrationNorthEast() {
        // Entity in bubble (1,1) migrating NE to (2,2) - but tie-breaking should prefer single axis
        // Make Y overshoot larger than X overshoot to force NORTH migration
        var sourceCoord = new BubbleCoordinate(1, 1);
        var sourceBubble = bubbleGrid.getBubble(sourceCoord);

        float boundaryX = gridConfig.cellMax(sourceCoord).x;
        float boundaryY = gridConfig.cellMax(sourceCoord).y;

        // Y overshoot = 3.0, X overshoot = 1.0 -> should migrate NORTH
        var position = new Point3f(
            boundaryX + MultiDirectionalMigration.HYSTERESIS_DISTANCE + 1.0f,
            boundaryY + MultiDirectionalMigration.HYSTERESIS_DISTANCE + 3.0f,
            50f
        );

        sourceBubble.addEntity("entity1", position, null);
        velocities.put("entity1", new Vector3f(1f, 1f, 0f));

        migration.checkMigrations(1);

        // Should migrate NORTH (Y axis dominates)
        var targetCoord = new BubbleCoordinate(2, 1);
        var targetBubble = bubbleGrid.getBubble(targetCoord);

        assertFalse(sourceBubble.getEntities().contains("entity1"));
        assertTrue(targetBubble.getEntities().contains("entity1"));
        assertEquals(1, migration.getMetrics().getMigrationCount(MigrationDirection.NORTH));
    }

    @Test
    void testMigrationNorthWest() {
        // Entity migrating with both N and W boundaries crossed
        // Make X overshoot larger to force WEST migration
        var sourceCoord = new BubbleCoordinate(1, 1);
        var sourceBubble = bubbleGrid.getBubble(sourceCoord);

        float boundaryX = gridConfig.cellMin(sourceCoord).x;
        float boundaryY = gridConfig.cellMax(sourceCoord).y;

        // X overshoot = 3.0, Y overshoot = 1.0 -> should migrate WEST
        var position = new Point3f(
            boundaryX - MultiDirectionalMigration.HYSTERESIS_DISTANCE - 3.0f,
            boundaryY + MultiDirectionalMigration.HYSTERESIS_DISTANCE + 1.0f,
            50f
        );

        sourceBubble.addEntity("entity1", position, null);
        velocities.put("entity1", new Vector3f(-1f, 1f, 0f));

        migration.checkMigrations(1);

        // Should migrate WEST (X axis dominates)
        var targetCoord = new BubbleCoordinate(1, 0);
        var targetBubble = bubbleGrid.getBubble(targetCoord);

        assertFalse(sourceBubble.getEntities().contains("entity1"));
        assertTrue(targetBubble.getEntities().contains("entity1"));
        assertEquals(1, migration.getMetrics().getMigrationCount(MigrationDirection.WEST));
    }

    @Test
    void testMigrationSouthEast() {
        // Entity migrating with both S and E boundaries crossed
        // Make X overshoot larger to force EAST migration
        var sourceCoord = new BubbleCoordinate(1, 1);
        var sourceBubble = bubbleGrid.getBubble(sourceCoord);

        float boundaryX = gridConfig.cellMax(sourceCoord).x;
        float boundaryY = gridConfig.cellMin(sourceCoord).y;

        // X overshoot = 3.0, Y overshoot = 1.0 -> should migrate EAST
        var position = new Point3f(
            boundaryX + MultiDirectionalMigration.HYSTERESIS_DISTANCE + 3.0f,
            boundaryY - MultiDirectionalMigration.HYSTERESIS_DISTANCE - 1.0f,
            50f
        );

        sourceBubble.addEntity("entity1", position, null);
        velocities.put("entity1", new Vector3f(1f, -1f, 0f));

        migration.checkMigrations(1);

        // Should migrate EAST (X axis dominates)
        var targetCoord = new BubbleCoordinate(1, 2);
        var targetBubble = bubbleGrid.getBubble(targetCoord);

        assertFalse(sourceBubble.getEntities().contains("entity1"));
        assertTrue(targetBubble.getEntities().contains("entity1"));
        assertEquals(1, migration.getMetrics().getMigrationCount(MigrationDirection.EAST));
    }

    @Test
    void testMigrationSouthWest() {
        // Entity migrating with both S and W boundaries crossed
        // Make Y overshoot larger to force SOUTH migration
        var sourceCoord = new BubbleCoordinate(1, 1);
        var sourceBubble = bubbleGrid.getBubble(sourceCoord);

        float boundaryX = gridConfig.cellMin(sourceCoord).x;
        float boundaryY = gridConfig.cellMin(sourceCoord).y;

        // Y overshoot = 3.0, X overshoot = 1.0 -> should migrate SOUTH
        var position = new Point3f(
            boundaryX - MultiDirectionalMigration.HYSTERESIS_DISTANCE - 1.0f,
            boundaryY - MultiDirectionalMigration.HYSTERESIS_DISTANCE - 3.0f,
            50f
        );

        sourceBubble.addEntity("entity1", position, null);
        velocities.put("entity1", new Vector3f(-1f, -1f, 0f));

        migration.checkMigrations(1);

        // Should migrate SOUTH (Y axis dominates)
        var targetCoord = new BubbleCoordinate(0, 1);
        var targetBubble = bubbleGrid.getBubble(targetCoord);

        assertFalse(sourceBubble.getEntities().contains("entity1"));
        assertTrue(targetBubble.getEntities().contains("entity1"));
        assertEquals(1, migration.getMetrics().getMigrationCount(MigrationDirection.SOUTH));
    }

    // ========== Diagonal Tie-Breaking Tests (CRITICAL) ==========

    @Test
    void testDiagonalTieBreakingNE_XAxisWins() {
        // Both X and Y overshoot are EQUAL -> X-axis should win (migrate EAST)
        var sourceCoord = new BubbleCoordinate(1, 1);
        var sourceBubble = bubbleGrid.getBubble(sourceCoord);

        float boundaryX = gridConfig.cellMax(sourceCoord).x;
        float boundaryY = gridConfig.cellMax(sourceCoord).y;

        // EQUAL overshoot: X = 2.0, Y = 2.0 -> should prefer X-axis (EAST)
        var position = new Point3f(
            boundaryX + MultiDirectionalMigration.HYSTERESIS_DISTANCE + 2.0f,
            boundaryY + MultiDirectionalMigration.HYSTERESIS_DISTANCE + 2.0f,
            50f
        );

        sourceBubble.addEntity("entity1", position, null);
        velocities.put("entity1", new Vector3f(1f, 1f, 0f));

        migration.checkMigrations(1);

        // Should migrate EAST (X-axis tie-breaker)
        var targetCoord = new BubbleCoordinate(1, 2);
        var targetBubble = bubbleGrid.getBubble(targetCoord);

        assertFalse(sourceBubble.getEntities().contains("entity1"));
        assertTrue(targetBubble.getEntities().contains("entity1"));
        assertEquals(1, migration.getMetrics().getMigrationCount(MigrationDirection.EAST),
                     "X-axis should win tie-breaking");
    }

    @Test
    void testDiagonalTieBreakingNW_XAxisWins() {
        // Both X and Y overshoot are EQUAL -> X-axis should win (migrate WEST)
        var sourceCoord = new BubbleCoordinate(1, 1);
        var sourceBubble = bubbleGrid.getBubble(sourceCoord);

        float boundaryX = gridConfig.cellMin(sourceCoord).x;
        float boundaryY = gridConfig.cellMax(sourceCoord).y;

        // EQUAL overshoot -> should prefer X-axis (WEST)
        var position = new Point3f(
            boundaryX - MultiDirectionalMigration.HYSTERESIS_DISTANCE - 2.0f,
            boundaryY + MultiDirectionalMigration.HYSTERESIS_DISTANCE + 2.0f,
            50f
        );

        sourceBubble.addEntity("entity1", position, null);
        velocities.put("entity1", new Vector3f(-1f, 1f, 0f));

        migration.checkMigrations(1);

        // Should migrate WEST (X-axis tie-breaker)
        var targetCoord = new BubbleCoordinate(1, 0);
        var targetBubble = bubbleGrid.getBubble(targetCoord);

        assertFalse(sourceBubble.getEntities().contains("entity1"));
        assertTrue(targetBubble.getEntities().contains("entity1"));
        assertEquals(1, migration.getMetrics().getMigrationCount(MigrationDirection.WEST));
    }

    @Test
    void testDiagonalTieBreakingSE_XAxisWins() {
        // Both X and Y overshoot are EQUAL -> X-axis should win (migrate EAST)
        var sourceCoord = new BubbleCoordinate(1, 1);
        var sourceBubble = bubbleGrid.getBubble(sourceCoord);

        float boundaryX = gridConfig.cellMax(sourceCoord).x;
        float boundaryY = gridConfig.cellMin(sourceCoord).y;

        // EQUAL overshoot -> should prefer X-axis (EAST)
        var position = new Point3f(
            boundaryX + MultiDirectionalMigration.HYSTERESIS_DISTANCE + 2.0f,
            boundaryY - MultiDirectionalMigration.HYSTERESIS_DISTANCE - 2.0f,
            50f
        );

        sourceBubble.addEntity("entity1", position, null);
        velocities.put("entity1", new Vector3f(1f, -1f, 0f));

        migration.checkMigrations(1);

        // Should migrate EAST (X-axis tie-breaker)
        var targetCoord = new BubbleCoordinate(1, 2);
        var targetBubble = bubbleGrid.getBubble(targetCoord);

        assertFalse(sourceBubble.getEntities().contains("entity1"));
        assertTrue(targetBubble.getEntities().contains("entity1"));
        assertEquals(1, migration.getMetrics().getMigrationCount(MigrationDirection.EAST));
    }

    @Test
    void testDiagonalTieBreakingSW_XAxisWins() {
        // Both X and Y overshoot are EQUAL -> X-axis should win (migrate WEST)
        var sourceCoord = new BubbleCoordinate(1, 1);
        var sourceBubble = bubbleGrid.getBubble(sourceCoord);

        float boundaryX = gridConfig.cellMin(sourceCoord).x;
        float boundaryY = gridConfig.cellMin(sourceCoord).y;

        // EQUAL overshoot -> should prefer X-axis (WEST)
        var position = new Point3f(
            boundaryX - MultiDirectionalMigration.HYSTERESIS_DISTANCE - 2.0f,
            boundaryY - MultiDirectionalMigration.HYSTERESIS_DISTANCE - 2.0f,
            50f
        );

        sourceBubble.addEntity("entity1", position, null);
        velocities.put("entity1", new Vector3f(-1f, -1f, 0f));

        migration.checkMigrations(1);

        // Should migrate WEST (X-axis tie-breaker)
        var targetCoord = new BubbleCoordinate(1, 0);
        var targetBubble = bubbleGrid.getBubble(targetCoord);

        assertFalse(sourceBubble.getEntities().contains("entity1"));
        assertTrue(targetBubble.getEntities().contains("entity1"));
        assertEquals(1, migration.getMetrics().getMigrationCount(MigrationDirection.WEST));
    }

    // ========== Hysteresis Tests ==========

    @Test
    void testHysteresisPreventsMigration() {
        // Entity is past boundary but NOT past hysteresis threshold
        var sourceCoord = new BubbleCoordinate(1, 1);
        var sourceBubble = bubbleGrid.getBubble(sourceCoord);

        float boundaryY = gridConfig.cellMax(sourceCoord).y;
        // Just past boundary but within hysteresis zone
        var position = new Point3f(150f, boundaryY + 1.0f, 50f);

        sourceBubble.addEntity("entity1", position, null);

        migration.checkMigrations(1);

        // Entity should NOT migrate (within hysteresis zone)
        assertTrue(sourceBubble.getEntities().contains("entity1"));
        assertEquals(0, migration.getMetrics().getTotalMigrations());
    }

    @Test
    void testHysteresisAllowsMigration() {
        // Entity is past hysteresis threshold
        var sourceCoord = new BubbleCoordinate(1, 1);
        var sourceBubble = bubbleGrid.getBubble(sourceCoord);

        float boundaryY = gridConfig.cellMax(sourceCoord).y;
        // Past hysteresis threshold
        var position = new Point3f(150f, boundaryY + MultiDirectionalMigration.HYSTERESIS_DISTANCE + 0.1f, 50f);

        sourceBubble.addEntity("entity1", position, null);

        migration.checkMigrations(1);

        // Entity SHOULD migrate
        assertFalse(sourceBubble.getEntities().contains("entity1"));
        assertEquals(1, migration.getMetrics().getTotalMigrations());
    }

    // ========== Cooldown Tests ==========

    @Test
    void testCooldownPreventsMigration() {
        // Perform first migration from (1,1) north to (2,1)
        var sourceCoord = new BubbleCoordinate(1, 1);
        var sourceBubble = bubbleGrid.getBubble(sourceCoord);

        float boundaryY = gridConfig.cellMax(sourceCoord).y;
        var position = new Point3f(150f, boundaryY + MultiDirectionalMigration.HYSTERESIS_DISTANCE + 0.1f, 50f);

        sourceBubble.addEntity("entity1", position, null);
        migration.checkMigrations(1);

        // First migration should succeed
        assertEquals(1, migration.getMetrics().getTotalMigrations());

        // Try to migrate again immediately (within cooldown) from (2,1) south to (1,1)
        var newSourceCoord = new BubbleCoordinate(2, 1);
        var newSourceBubble = bubbleGrid.getBubble(newSourceCoord);

        // Move entity past south boundary
        float newBoundaryY = gridConfig.cellMin(newSourceCoord).y;
        var newPosition = new Point3f(150f, newBoundaryY - MultiDirectionalMigration.HYSTERESIS_DISTANCE - 0.1f, 50f);
        newSourceBubble.updateEntityPosition("entity1", newPosition);

        // Attempt migration within cooldown (tick 2, cooldown expires at tick 31)
        migration.checkMigrations(2);

        // Second migration should be blocked by cooldown
        assertEquals(1, migration.getMetrics().getTotalMigrations(), "Migration should be blocked by cooldown");
    }

    @Test
    void testCooldownExpires() {
        // Perform first migration at tick 1 from (1,1) north to (2,1)
        var sourceCoord = new BubbleCoordinate(1, 1);
        var sourceBubble = bubbleGrid.getBubble(sourceCoord);

        float boundaryY = gridConfig.cellMax(sourceCoord).y;
        var position = new Point3f(150f, boundaryY + MultiDirectionalMigration.HYSTERESIS_DISTANCE + 0.1f, 50f);

        sourceBubble.addEntity("entity1", position, null);
        migration.checkMigrations(1);

        assertEquals(1, migration.getMetrics().getTotalMigrations());

        // Move entity past south boundary of (2,1) to migrate to (1,1)
        var newSourceCoord = new BubbleCoordinate(2, 1);
        var newSourceBubble = bubbleGrid.getBubble(newSourceCoord);

        float newBoundaryY = gridConfig.cellMin(newSourceCoord).y;
        var newPosition = new Point3f(150f, newBoundaryY - MultiDirectionalMigration.HYSTERESIS_DISTANCE - 0.1f, 50f);
        newSourceBubble.updateEntityPosition("entity1", newPosition);

        // Attempt migration after cooldown expires (tick 32, cooldown expired at tick 31)
        migration.checkMigrations(32);

        // Second migration should succeed
        assertEquals(2, migration.getMetrics().getTotalMigrations(), "Migration should succeed after cooldown");
    }

    // ========== Edge Case Tests ==========

    @Test
    void testMigrationAtGridBoundary() {
        // Entity at grid edge (row 2, col 2) cannot migrate north or east
        var sourceCoord = new BubbleCoordinate(2, 2);
        var sourceBubble = bubbleGrid.getBubble(sourceCoord);

        // Position past north boundary (out of grid)
        float boundaryY = gridConfig.cellMax(sourceCoord).y;
        var position = new Point3f(250f, boundaryY + MultiDirectionalMigration.HYSTERESIS_DISTANCE + 0.1f, 50f);

        sourceBubble.addEntity("entity1", position, null);
        migration.checkMigrations(1);

        // Entity should NOT migrate (target out of bounds)
        assertTrue(sourceBubble.getEntities().contains("entity1"));
        assertEquals(0, migration.getMetrics().getTotalMigrations());
    }

    @Test
    void testEntityRetention() {
        // Add multiple entities to different bubbles
        int entityCount = 0;
        for (int row = 0; row < gridConfig.rows(); row++) {
            for (int col = 0; col < gridConfig.columns(); col++) {
                var coord = new BubbleCoordinate(row, col);
                var bubble = bubbleGrid.getBubble(coord);

                var center = gridConfig.cellCenter(coord);
                bubble.addEntity("entity-" + row + "-" + col, center, null);
                entityCount++;
            }
        }

        int initialCount = entityCount;

        // Run migration for many ticks
        for (int tick = 1; tick <= 1000; tick++) {
            migration.checkMigrations(tick);

            // Count entities across all bubbles
            int currentCount = 0;
            for (int row = 0; row < gridConfig.rows(); row++) {
                for (int col = 0; col < gridConfig.columns(); col++) {
                    var bubble = bubbleGrid.getBubble(new BubbleCoordinate(row, col));
                    currentCount += bubble.entityCount();
                }
            }

            assertEquals(initialCount, currentCount, "Entity count mismatch at tick " + tick);
        }
    }

    @Test
    void testMetricsAccuracy() {
        // Migrate entities in different directions
        var migrations = new java.util.HashMap<MigrationDirection, Integer>();

        // North migration
        var coord1 = new BubbleCoordinate(0, 1);
        var bubble1 = bubbleGrid.getBubble(coord1);
        float boundaryY1 = gridConfig.cellMax(coord1).y;
        bubble1.addEntity("e1", new Point3f(150f, boundaryY1 + 3.0f, 50f), null);
        migration.checkMigrations(1);
        migrations.put(MigrationDirection.NORTH, 1);

        // East migration
        var coord2 = new BubbleCoordinate(1, 0);
        var bubble2 = bubbleGrid.getBubble(coord2);
        float boundaryX2 = gridConfig.cellMax(coord2).x;
        bubble2.addEntity("e2", new Point3f(boundaryX2 + 3.0f, 150f, 50f), null);
        migration.checkMigrations(50); // After cooldown
        migrations.put(MigrationDirection.EAST, 1);

        // Verify metrics
        for (var entry : migrations.entrySet()) {
            assertEquals((long) entry.getValue(), migration.getMetrics().getMigrationCount(entry.getKey()),
                        "Incorrect count for direction: " + entry.getKey());
        }

        assertEquals(2, migration.getMetrics().getTotalMigrations());
    }

    @Test
    void testVelocityPreservation() {
        // Verify velocity is preserved across migration
        var sourceCoord = new BubbleCoordinate(1, 1);
        var sourceBubble = bubbleGrid.getBubble(sourceCoord);

        float boundaryY = gridConfig.cellMax(sourceCoord).y;
        var position = new Point3f(150f, boundaryY + 3.0f, 50f);

        var velocity = new Vector3f(5f, 10f, 2f);
        sourceBubble.addEntity("entity1", position, null);
        velocities.put("entity1", velocity);

        migration.checkMigrations(1);

        // Verify velocity still exists and is unchanged
        assertTrue(velocities.containsKey("entity1"));
        assertEquals(velocity, velocities.get("entity1"));
    }

    @Test
    void testMultipleEntitiesMigratingSimultaneously() {
        // Multiple entities crossing boundaries in same tick
        for (int i = 0; i < 5; i++) {
            var coord = new BubbleCoordinate(0, i % 3);
            var bubble = bubbleGrid.getBubble(coord);

            float boundaryY = gridConfig.cellMax(coord).y;
            bubble.addEntity("entity-" + i, new Point3f(50f + i * 10, boundaryY + 3.0f, 50f), null);
        }

        migration.checkMigrations(1);

        // All should migrate successfully
        assertTrue(migration.getMetrics().getTotalMigrations() >= 3, // At least 3 (column 0,1,2)
                   "Multiple entities should migrate");
    }
}
