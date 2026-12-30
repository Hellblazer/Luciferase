/*
 * Copyright (c) 2026 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.lucien.balancing.fault;

import com.hellblazer.luciferase.lucien.forest.ghost.DistributedGhostManager;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostElement;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostLayer;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostType;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostChannel;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostBoundaryDetector;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostAlgorithm;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static com.hellblazer.luciferase.lucien.balancing.fault.RecoveryAssertions.assertRecovered;

/**
 * Tests for DefaultPartitionRecovery ghost layer integration (Phase A.1, Modification #3).
 * <p>
 * Tests the setGhostManager() method and verifies that recovery validation
 * uses the real ghost layer instead of a mock.
 *
 * @author Hal Hildebrand
 */
class DefaultPartitionRecoveryGhostIntegrationTest {

    private DefaultPartitionRecovery recovery;
    private PartitionTopology topology;
    private UUID partitionId;

    @BeforeEach
    void setUp() {
        partitionId = UUID.randomUUID();
        topology = new InMemoryPartitionTopology();

        // Register some partitions
        var partition0 = UUID.randomUUID();
        var partition1 = UUID.randomUUID();
        topology.register(partition0, 0);
        topology.register(partition1, 1);
        topology.register(partitionId, 2);

        // Create recovery coordinator
        // enableSimulatedRecovery() opts into scaffolding — real recovery is not implemented.
        recovery = new DefaultPartitionRecovery(partitionId, topology);
        recovery.enableSimulatedRecovery();
    }

    /** The manager set is the one recovery validates: one with no ghost layer to give fails it. */
    @Test
    @SuppressWarnings("unchecked")
    void testSetGhostManagerStoresReference() throws Exception {
        var ghostManager = Mockito.mock(DistributedGhostManager.class); // getGhostLayer() answers null
        recovery.setGhostManager(ghostManager);

        var result = recovery.recover(partitionId, new SimpleFaultHandler(FaultConfiguration.defaultConfig())).get();

        assertFalse(result.success(), result::toString);
        assertTrue(result.statusMessage().contains("Ghost layer is null"), result::statusMessage);
        Mockito.verify(ghostManager).getGhostLayer();
    }

    @Test
    @SuppressWarnings("unchecked")
    void aLayerWithAGhostOfAnUnknownRankFailsRecovery() throws Exception {
        var result = recoverWith(9, java.util.OptionalInt.empty());

        assertFalse(result.success(), result::toString);
        assertTrue(result.statusMessage().contains("rank 9 is not in the topology"), result::statusMessage);
    }

    @Test
    @SuppressWarnings("unchecked")
    void aLayerWithAGhostInAnotherRanksCellFailsRecovery() throws Exception {
        var result = recoverWith(0, java.util.OptionalInt.of(1));

        assertFalse(result.success(), result::toString);
        assertTrue(result.statusMessage().contains("belongs to rank 1"), result::statusMessage);
    }

    /** The owner registered through a real manager, and held by its boundary detector, is the one validated against. */
    @Test
    @SuppressWarnings("unchecked")
    void aCellRegisteredThroughTheRealManagerFailsRecovery() throws Exception {
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        var detector = new GhostBoundaryDetector<>(octree, octree.getNeighborDetector(), GhostType.FACES,
                                                   GhostAlgorithm.MINIMAL);
        GhostChannel<MortonKey, LongEntityID, String> channel = Mockito.mock(GhostChannel.class);
        var manager = new DistributedGhostManager<>(octree, channel, detector);
        var cell = new MortonKey(0L, (byte) 3);
        manager.setElementOwner(cell, 1);
        manager.getGhostLayer()
               .addGhostElement(new GhostElement<>(cell, new LongEntityID(1L), "ghost", new javax.vecmath.Point3f(), 0,
                                                   0L));
        recovery.setGhostManager(manager);

        var result = recovery.recover(partitionId, new SimpleFaultHandler(FaultConfiguration.defaultConfig()))
                             .get(60, java.util.concurrent.TimeUnit.SECONDS);

        assertFalse(result.success(), result::toString);
        assertTrue(result.statusMessage().contains("belongs to rank 1"), result::statusMessage);
    }

    /** Recover with a layer of one ghost of {@code rank}, in a cell the manager has registered to {@code owner}. */
    @SuppressWarnings("unchecked")
    private RecoveryResult recoverWith(int rank, java.util.OptionalInt owner) throws Exception {
        var layer = new GhostLayer<MortonKey, LongEntityID, String>(GhostType.FACES);
        layer.addGhostElement(new GhostElement<>(new MortonKey(0L, (byte) 3), new LongEntityID(1L), "ghost",
                                                 new javax.vecmath.Point3f(), rank, 0L));
        DistributedGhostManager<MortonKey, LongEntityID, String> manager = Mockito.mock(DistributedGhostManager.class);
        Mockito.when(manager.getGhostLayer()).thenReturn(layer);
        Mockito.when(manager.registeredOwner(Mockito.any())).thenReturn(owner);
        recovery.setGhostManager(manager);
        return recovery.recover(partitionId, new SimpleFaultHandler(FaultConfiguration.defaultConfig()))
                       .get(60, java.util.concurrent.TimeUnit.SECONDS);
    }

    /**
     * Test that validation uses the real ghost layer when available.
     * <p>
     * Expected behavior: When a ghost manager is set, recovery validation
     * should use the real ghost layer (via ghostManager.getGhostLayer())
     * instead of a mock object.
     */
    @Test
    @SuppressWarnings("unchecked")
    void testValidationUsesRealGhostLayer() throws Exception {
        // Create a mock ghost manager with a real-looking ghost layer
        var ghostManager = Mockito.mock(DistributedGhostManager.class);
        var ghostLayer = Mockito.mock(GhostLayer.class);

        // Configure mock to return the ghost layer
        Mockito.when(ghostManager.getGhostLayer()).thenReturn(ghostLayer);

        // Set the ghost manager BEFORE recovery
        recovery.setGhostManager(ghostManager);

        // Create a simple fault handler
        var faultHandler = new SimpleFaultHandler(FaultConfiguration.defaultConfig());

        // Perform recovery - this should use the real ghost layer
        var result = recovery.recover(partitionId, faultHandler).get();

        // Verify recovery completed successfully
        assertRecovered(result, "Recovery should succeed with ghost layer");

        // Verify that getGhostLayer() was called during recovery
        // (This proves we're using the real ghost layer, not a mock)
        Mockito.verify(ghostManager, Mockito.atLeastOnce()).getGhostLayer();
    }

    /**
     * Test that recovery works even without a ghost manager set.
     * <p>
     * Expected behavior: Recovery should gracefully handle the case where
     * no ghost manager is set (backwards compatibility).
     */
    @Test
    void testRecoveryWorksWithoutGhostManager() throws Exception {
        // Don't set a ghost manager - should still work

        // Create a simple fault handler
        var faultHandler = new SimpleFaultHandler(FaultConfiguration.defaultConfig());

        // Perform recovery - should work without ghost manager (uses mock)
        var result = recovery.recover(partitionId, faultHandler).get();

        // With simulation enabled, the scaffolding pipeline completes even without a ghost manager.
        assertRecovered(result,
                  "Simulated recovery should complete without a ghost manager (scaffolding, not real state restoration)");
    }

    /** A ghost manager set after another takes its place: recovery reads the second's layer and not the first's. */
    @Test
    @SuppressWarnings("unchecked")
    void testGhostManagerCanBeUpdated() throws Exception {
        // Set first ghost manager
        var ghostManager1 = Mockito.mock(DistributedGhostManager.class);
        var ghostLayer1 = Mockito.mock(GhostLayer.class);
        Mockito.when(ghostManager1.getGhostLayer()).thenReturn(ghostLayer1);

        recovery.setGhostManager(ghostManager1);

        // Set second ghost manager (update)
        var ghostManager2 = Mockito.mock(DistributedGhostManager.class);
        var ghostLayer2 = Mockito.mock(GhostLayer.class);
        Mockito.when(ghostManager2.getGhostLayer()).thenReturn(ghostLayer2);

        recovery.setGhostManager(ghostManager2);

        var result = recovery.recover(partitionId, new SimpleFaultHandler(FaultConfiguration.defaultConfig())).get();

        assertRecovered(result, "Recovery should succeed with the second ghost manager");
        Mockito.verify(ghostManager2, Mockito.atLeastOnce()).getGhostLayer();
        Mockito.verify(ghostManager1, Mockito.never()).getGhostLayer();
    }
}
