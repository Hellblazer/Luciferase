/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase Simulation Framework.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program.  If not, see
 * <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.simulation.ghost;

import com.hellblazer.luciferase.simulation.bubble.BubbleBounds;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.simulation.entity.StringEntityID;
import com.hellblazer.luciferase.simulation.events.EntityUpdateEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Test suite for null safety fixes in GhostStateManager (Luciferase-r73c).
 * <p>
 * Verifies fail-fast validation approach:
 * - updateGhost() rejects null positions
 * - SimulationGhostEntity constructor validates ghost position
 * - Dead reckoning fallback uses validated non-null position
 * - Stress test verifies no NullPointerException under load
 *
 * @author hal.hildebrand
 */
class GhostStateManagerNullSafetyTest {

    private GhostStateManager manager;
    private BubbleBounds bounds;
    private UUID sourceBubbleId;
    private TestClock testClock;

    // Fixed injected-clock base so event/query timestamps are deterministic (Luciferase-qqx7i).
    private static final long CLOCK_BASE_MS = 1_000L;

    @BeforeEach
    void setUp() {
        // Create bounds from root tetrahedron at level 10 (same pattern as GhostStateManagerTest)
        var rootKey = com.hellblazer.luciferase.lucien.tetree.TetreeKey.create((byte) 10, 0L, 0L);
        bounds = BubbleBounds.fromTetreeKey(rootKey);

        manager = new GhostStateManager(bounds, 1000); // 1000 max ghosts
        testClock = new TestClock(CLOCK_BASE_MS);
        manager.setClock(testClock);
        sourceBubbleId = UUID.randomUUID();
    }

    /**
     * Test: updateGhost with null position throws NullPointerException.
     */
    @Test
    void testUpdateGhostNullPositionThrows() {
        var entityId = new StringEntityID("entity1");

        // A null position is rejected at the boundary: EntityUpdateEvent's compact constructor guards
        // it before any vecmath deref (Luciferase-0frcy regression — the guard was moved behind the
        // Point3f copy and lost its actionable message). Construction is the guarded operation, so it
        // is exercised inside assertThrows.
        var exception = assertThrows(NullPointerException.class, () -> {
            var event = new EntityUpdateEvent(
                entityId,
                null,  // null position - should throw
                new Point3f(1.0f, 0.0f, 0.0f),
                testClock.currentTimeMillis(),
                100L // lamport clock
            );
            manager.updateGhost(sourceBubbleId, event);
        });

        assertTrue(exception.getMessage().contains("position must not be null"),
                  "Exception message should explain null position: " + exception.getMessage());
        assertTrue(exception.getMessage().contains("entity1"),
                  "Exception message should include entity ID: " + exception.getMessage());
    }

    /**
     * Test: updateGhost with valid position succeeds.
     */
    @Test
    void testUpdateGhostValidPositionSucceeds() {
        var entityId = new StringEntityID("entity1");
        var position = new Point3f(10.0f, 10.0f, 10.0f);
        long timestamp = 1000L;

        var event = new EntityUpdateEvent(
            entityId,
            position,
            new Point3f(1.0f, 0.0f, 0.0f),
            timestamp,
            100L
        );

        // Should succeed without throwing
        assertDoesNotThrow(() -> {
            manager.updateGhost(sourceBubbleId, event);
        });

        // Verify ghost was created (query at same timestamp as update)
        var ghostPos = manager.getGhostPosition(entityId, timestamp);
        assertNotNull(ghostPos, "Ghost position should not be null");
        assertEquals(10.0f, ghostPos.x, 0.01f);
        assertEquals(10.0f, ghostPos.y, 0.01f);
        assertEquals(10.0f, ghostPos.z, 0.01f);
    }

    /**
     * Test: Dead reckoning fallback uses validated position (doesn't throw).
     * <p>
     * This test verifies the fix prevents the original vulnerability where:
     * 1. Dead reckoning returns null
     * 2. Fallback to state.ghostEntity.position()
     * 3. position() was also null → NullPointerException
     * <p>
     * With fail-fast validation, position() is guaranteed non-null,
     * so the fallback is safe.
     */
    @Test
    void testDeadReckoningFallbackSafe() {
        var entityId = new StringEntityID("entity1");
        var initialPosition = new Point3f(10.0f, 10.0f, 10.0f);

        // Create ghost with valid position
        var event = new EntityUpdateEvent(
            entityId,
            initialPosition,
            new Point3f(0.0f, 0.0f, 0.0f), // zero velocity
            testClock.currentTimeMillis(),
            100L
        );
        manager.updateGhost(sourceBubbleId, event);

        // Get position at much later time (dead reckoning may return null for old ghost)
        var futureTime = testClock.currentTimeMillis() + 100_000; // 100 seconds later
        var position = manager.getGhostPosition(entityId, futureTime);

        // Should not throw NullPointerException (position guaranteed non-null)
        assertNotNull(position, "Position should not be null (fallback to last known)");
        // Position should be clamped initial position (dead reckoning uses last known if stale)
        assertEquals(10.0f, position.x, 1.0f);  // Allow some tolerance for clamping
        assertEquals(10.0f, position.y, 1.0f);
        assertEquals(10.0f, position.z, 1.0f);
    }

    /**
     * Test: No NullPointerException in 10K ghost updates stress test.
     */
    @Test
    void testStressTestNoNullPointerException() {
        var entityCount = 10_000;

        var random = new java.util.Random(42L);
        var positions = new Point3f[entityCount];

        // Create and update 10K ghosts
        for (int i = 0; i < entityCount; i++) {
            var entityId = new StringEntityID("entity" + i);
            var position = new Point3f(
                random.nextFloat() * 100,
                random.nextFloat() * 100,
                random.nextFloat() * 100
            );
            positions[i] = position;

            var event = new EntityUpdateEvent(
                entityId,
                position,
                new Point3f(1.0f, 0.0f, 0.0f),
                testClock.currentTimeMillis(),
                100L + i
            );

            // Should not throw NullPointerException
            assertDoesNotThrow(() -> {
                manager.updateGhost(sourceBubbleId, event);
            }, "Ghost update should not throw for entity" + i);
        }

        // The manager admits at most maxGhosts (1000) distinct entities and drops updates for the rest
        assertEquals(1000, manager.getActiveGhostCount(), "ghost count must be capped at the 1000 limit");

        // Get positions for all ghosts (stress test getGhostPosition) at the update timestamp
        var currentTime = testClock.currentTimeMillis();
        for (int i = 0; i < entityCount; i++) {
            var entityId = new StringEntityID("entity" + i);
            var position = manager.getGhostPosition(entityId, currentTime);

            if (i < 1000) {
                // Admitted: the position at the update time is the reported one, clamped into the bounds
                assertNotNull(position, "admitted ghost entity" + i + " must have a position");
                assertTrue(bounds.contains(position), "position of entity" + i + " must lie inside the bounds");
                if (bounds.contains(positions[i])) {
                    assertEquals(positions[i].x, position.x, 0.01f, "x of entity" + i);
                    assertEquals(positions[i].y, position.y, 0.01f, "y of entity" + i);
                    assertEquals(positions[i].z, position.z, 0.01f, "z of entity" + i);
                }
            } else {
                assertNull(position, "entity" + i + " was dropped at the ghost limit");
            }
        }
    }

    /**
     * Test: SimulationGhostEntity constructor validates ghost position.
     * <p>
     * Note: This test creates SimulationGhostEntity directly (bypassing GhostStateManager)
     * to verify the record's compact constructor validation.
     */
    @Test
    void testSimulationGhostEntityConstructorValidation() {
        var entityId = new StringEntityID("entity1");
        var position = new Point3f(10.0f, 10.0f, 10.0f);

        // GhostEntityHalo rejects a null position, so a SimulationGhostEntity cannot be built around one
        assertThrows(NullPointerException.class,
                     () -> new com.hellblazer.luciferase.lucien.forest.ghost.GhostEntityHalo<>(
                         entityId, new Object(), null, null, "src", 1L));

        var halo = new com.hellblazer.luciferase.lucien.forest.ghost.GhostEntityHalo<StringEntityID, Object>(
            entityId, new Object(), position, null, "src", 1L);
        var velocity = new javax.vecmath.Vector3f(1f, 2f, 3f);

        // The record's compact constructor guards every component (defense-in-depth)
        assertThrows(NullPointerException.class,
                     () -> new SimulationGhostEntity<>(null, sourceBubbleId, 1L, 0L, 1L, velocity));
        assertThrows(NullPointerException.class,
                     () -> new SimulationGhostEntity<>(halo, null, 1L, 0L, 1L, velocity));
        assertThrows(NullPointerException.class,
                     () -> new SimulationGhostEntity<>(halo, sourceBubbleId, 1L, 0L, 1L, null));

        // A valid ghost keeps its position and takes a defensive copy of the velocity
        var ghost = new SimulationGhostEntity<>(halo, sourceBubbleId, 1L, 0L, 1L, velocity);
        assertEquals(position, ghost.position());
        velocity.set(9f, 9f, 9f);
        assertEquals(new javax.vecmath.Vector3f(1f, 2f, 3f), ghost.velocity(),
                     "velocity must be copied, not aliased");
    }

    /**
     * Test: Multiple ghosts from same bubble don't interfere.
     */
    @Test
    void testMultipleGhostsFromSameBubble() {
        var entityId1 = new StringEntityID("entity1");
        var entityId2 = new StringEntityID("entity2");
        var position1 = new Point3f(10.0f, 10.0f, 10.0f);
        var position2 = new Point3f(20.0f, 20.0f, 20.0f);
        long timestamp = 1000L;

        // Create two ghosts from same bubble
        manager.updateGhost(sourceBubbleId, new EntityUpdateEvent(entityId1, position1, new Point3f(0.0f, 0.0f, 0.0f), timestamp, 100L));
        manager.updateGhost(sourceBubbleId, new EntityUpdateEvent(entityId2, position2, new Point3f(0.0f, 0.0f, 0.0f), timestamp, 101L));

        // Both should have valid positions (query at same timestamp as updates)
        var pos1 = manager.getGhostPosition(entityId1, timestamp);
        var pos2 = manager.getGhostPosition(entityId2, timestamp);

        assertNotNull(pos1, "Entity1 position should not be null");
        assertNotNull(pos2, "Entity2 position should not be null");

        assertEquals(10.0f, pos1.x, 0.01f);
        assertEquals(20.0f, pos2.x, 0.01f);
    }

    /**
     * Test: Ghost position update with same entity ID doesn't throw NullPointerException.
     * (This is a null safety test, not a dead reckoning test)
     */
    @Test
    void testGhostPositionUpdate() {
        var entityId = new StringEntityID("entity1");
        var position1 = new Point3f(10.0f, 10.0f, 10.0f);
        var position2 = new Point3f(20.0f, 20.0f, 20.0f);

        // Create ghost with initial position - should not throw
        assertDoesNotThrow(() -> {
            manager.updateGhost(sourceBubbleId, new EntityUpdateEvent(entityId, position1, new Point3f(0.0f, 0.0f, 0.0f), 1000L, 100L));
        });

        // Update ghost with new position - should not throw
        assertDoesNotThrow(() -> {
            manager.updateGhost(sourceBubbleId, new EntityUpdateEvent(entityId, position2, new Point3f(0.0f, 0.0f, 0.0f), 2000L, 101L));
        });

        // Verify ghost still exists and position is not null (null safety check)
        // A ghost at rest works the 10 unit error off over 30 ticks, never passing the new position
        for (int tick = 0; tick <= 32; tick++) {
            var expected = 10f + 10f * Math.min(tick, 30) / 30;
            var pos = manager.getGhostPosition(entityId, 2000L);
            assertEquals(expected, pos.x, 1e-4f);
            assertEquals(expected, pos.y, 1e-4f);
            assertEquals(expected, pos.z, 1e-4f);
            manager.tick(2000L);
        }
    }
}
