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

import com.hellblazer.luciferase.common.time.TestClock;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.simulation.bubble.TetreeBubbleGrid;
import com.hellblazer.luciferase.simulation.distributed.integration.EntityAccountant;
import com.hellblazer.luciferase.simulation.topology.BubbleMover;
import com.hellblazer.luciferase.simulation.topology.MoveProposal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for BubbleMover boundary relocation.
 *
 * @author hal.hildebrand
 */
class BubbleMoverTest {
    private static final TestClock JC1KH_CLOCK = new TestClock(1_000L); // determinism mandate (Luciferase-jc1kh)

    private TetreeBubbleGrid bubbleGrid;
    private EntityAccountant accountant;
    private TopologyMetrics metrics;
    private BubbleMover mover;

    @BeforeEach
    void setUp() {
        bubbleGrid = new TetreeBubbleGrid((byte) 2);
        accountant = new EntityAccountant();
        metrics = new TopologyMetrics();
        mover = new BubbleMover(bubbleGrid, accountant, metrics);
    }

    @Test
    void testMovePreservesEntityCount() {
        // Create bubble with entities
        bubbleGrid.createBubbles(1, (byte) 1, 10);
        var bubble = bubbleGrid.getAllBubbles().iterator().next();
        addEntities(bubble, 500);

        int entitiesBefore = accountant.entitiesInBubble(bubble.id()).size();
        assertEquals(500, entitiesBefore, "Should have 500 entities before move");

        // Get current centroid
        var currentBounds = bubble.bounds();
        var currentCentroid = currentBounds.centroid();

        // Calculate new center (small shift toward cluster)
        var clusterCentroid = new Point3f(
            (float) currentCentroid.getX() + 0.5f,
            (float) currentCentroid.getY() + 0.5f,
            (float) currentCentroid.getZ() + 0.5f
        );

        var newCenter = new Point3f(
            (float) currentCentroid.getX() + 0.1f,
            (float) currentCentroid.getY() + 0.1f,
            (float) currentCentroid.getZ() + 0.1f
        );

        // Create move proposal
        var proposal = new MoveProposal(
            UUID.randomUUID(),
            bubble.id(),
            newCenter,
            clusterCentroid,
            DigestAlgorithm.DEFAULT.getOrigin(),
            JC1KH_CLOCK.currentTimeMillis()
        );

        // Execute move
        var result = mover.execute(proposal);

        // BubbleMover relocation is not implemented, and nothing plans it: execute() must NOT
        // report success for a no-op move. It returns a clear "not yet implemented" failure.
        assertFalse(result.success(), "Move must report failure while relocation is unimplemented");
        assertTrue(result.message().contains("not yet implemented"),
                   "Failure message must state the operation is not yet implemented: " + result.message());

        // Entities must remain untouched even on the deferred-failure path.
        int entitiesAfter = accountant.entitiesInBubble(bubble.id()).size();
        assertEquals(entitiesBefore, entitiesAfter, "Entity count should be unchanged");

        // Verify no duplicates
        var validation = accountant.validate();
        assertTrue(validation.success(), "Entity validation should pass: " + validation.details());
    }

    @Test
    void testMoveRejectsNonexistentBubble() {
        var proposal = new MoveProposal(
            UUID.randomUUID(),
            UUID.randomUUID(), // Non-existent bubble
            new Point3f(1.0f, 1.0f, 1.0f),
            new Point3f(2.0f, 2.0f, 2.0f),
            DigestAlgorithm.DEFAULT.getOrigin(),
            JC1KH_CLOCK.currentTimeMillis()
        );

        var result = mover.execute(proposal);

        assertFalse(result.success(), "Should reject non-existent bubble");
        assertTrue(result.message().contains("not found"), "Should mention bubble not found");
    }

    @Test
    void testMoveOfEmptyBubbleFailsAsNotYetImplemented() {
        // Create bubble with no entities
        bubbleGrid.createBubbles(1, (byte) 1, 10);
        var bubble = bubbleGrid.getAllBubbles().iterator().next();

        var proposal = new MoveProposal(
            UUID.randomUUID(),
            bubble.id(),
            new Point3f(1.0f, 1.0f, 1.0f),
            new Point3f(2.0f, 2.0f, 2.0f),
            DigestAlgorithm.DEFAULT.getOrigin(),
            JC1KH_CLOCK.currentTimeMillis()
        );

        var result = mover.execute(proposal);

        // A grid-created bubble has bounds before it holds any entity, so the "no bounds" check in
        // execute() does not fire for an empty one. It reaches the unimplemented-relocation failure,
        // and no entity appears or disappears.
        assertFalse(result.success(), "A move of an empty bubble must not report success");
        assertTrue(result.message().contains("not yet implemented"),
                   "Failure message must state the operation is not yet implemented: " + result.message());
        assertEquals(0, result.entitiesBefore(), "Empty bubble has no entities before the move");
        assertEquals(0, result.entitiesAfter(), "Empty bubble has no entities after the move");
    }

    @Test
    void testMoveRejectsBubbleThatLostItsLastEntity() {
        // An entity added and then removed leaves the bubble with no entity-derived bounds, so
        // bounds() is null and execute() rejects the move before it reaches the unimplemented step.
        bubbleGrid.createBubbles(1, (byte) 1, 10);
        var bubble = bubbleGrid.getAllBubbles().iterator().next();
        var entityId = UUID.randomUUID();
        bubble.addEntity(entityId.toString(), new Point3f(0.1f, 0.1f, 0.1f), null);
        bubble.removeEntity(entityId.toString());
        assertNull(bubble.bounds(), "Precondition: a bubble with no entity has no bounds");

        var proposal = new MoveProposal(
            UUID.randomUUID(),
            bubble.id(),
            new Point3f(1.0f, 1.0f, 1.0f),
            new Point3f(2.0f, 2.0f, 2.0f),
            DigestAlgorithm.DEFAULT.getOrigin(),
            JC1KH_CLOCK.currentTimeMillis()
        );

        var result = mover.execute(proposal);

        assertFalse(result.success(), "A bubble with no bounds cannot be moved");
        assertTrue(result.message().contains("no bounds"),
                   "Failure message must name the missing bounds: " + result.message());
    }

    @Test
    void testMoveValidatesEntityConservation() {
        // Create bubble with entities
        bubbleGrid.createBubbles(1, (byte) 1, 10);
        var bubble = bubbleGrid.getAllBubbles().iterator().next();
        addEntities(bubble, 1000);

        var currentBounds = bubble.bounds();
        var currentCentroid = currentBounds.centroid();

        var clusterCentroid = new Point3f(
            (float) currentCentroid.getX() + 0.5f,
            (float) currentCentroid.getY() + 0.5f,
            (float) currentCentroid.getZ() + 0.5f
        );

        var newCenter = new Point3f(
            (float) currentCentroid.getX() + 0.1f,
            (float) currentCentroid.getY() + 0.1f,
            (float) currentCentroid.getZ() + 0.1f
        );

        var proposal = new MoveProposal(
            UUID.randomUUID(),
            bubble.id(),
            newCenter,
            clusterCentroid,
            DigestAlgorithm.DEFAULT.getOrigin(),
            JC1KH_CLOCK.currentTimeMillis()
        );

        var result = mover.execute(proposal);

        // Relocation is not implemented, and nothing plans it: a no-op move must report failure,
        // not success. Entity conservation must still hold on the failure path.
        assertFalse(result.success(), "Move must report failure while relocation is unimplemented");
        assertTrue(result.message().contains("not yet implemented"),
                   "Failure message must state the operation is not yet implemented: " + result.message());
        assertEquals(result.entitiesBefore(), result.entitiesAfter(), "Entity count should be unchanged");

        // Verify Accountant validation passes
        var validation = accountant.validate();
        assertTrue(validation.success(), "Entity validation should pass");
        assertEquals(0, validation.errorCount(), "Should have no validation errors");
    }

    @Test
    void testMoveNullProposalThrows() {
        assertThrows(NullPointerException.class, () -> {
            mover.execute(null);
        }, "Should reject null proposal");
    }

    @Test
    void testConstructorNullBubbleGridThrows() {
        assertThrows(NullPointerException.class, () -> {
            new BubbleMover(null, accountant, metrics);
        }, "Should reject null bubble grid");
    }

    @Test
    void testConstructorNullAccountantThrows() {
        assertThrows(NullPointerException.class, () -> {
            new BubbleMover(bubbleGrid, null, metrics);
        }, "Should reject null accountant");
    }

    @Test
    void testConstructorNullMetricsThrows() {
        assertThrows(NullPointerException.class, () -> {
            new BubbleMover(bubbleGrid, accountant, null);
        }, "Should reject null metrics");
    }

    // Helper method

    private void addEntities(com.hellblazer.luciferase.simulation.bubble.EnhancedBubble bubble, int count) {
        for (int i = 0; i < count; i++) {
            var entityId = UUID.randomUUID();
            bubble.addEntity(
                entityId.toString(),
                new Point3f(i * 0.01f, i * 0.01f, i * 0.01f),
                null
            );
            accountant.register(bubble.id(), entityId);
        }
    }
}
