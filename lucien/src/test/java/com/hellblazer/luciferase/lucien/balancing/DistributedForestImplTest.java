/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien.balancing;

import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.forest.Forest;
import com.hellblazer.luciferase.lucien.forest.ghost.DistributedGhostManager;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostElement;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostLayer;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostType;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Tests for DistributedForestImpl wrapper class.
 *
 * <p>Verifies:
 * <ul>
 *   <li>Correct delegation to local forest</li>
 *   <li>Ghost manager integration</li>
 *   <li>Partition registry coordination</li>
 *   <li>Query routing across partitions</li>
 * </ul>
 *
 * <p>The per-method {@code @Timeout} is a hang guard, not a speed bound (Luciferase-8znoq.56): 60 s. At 5 s it failed
 * on a CI runner that stalled the whole JVM for 5-6 s inside a method that only logs and returns.
 *
 * @author hal.hildebrand
 */
public class DistributedForestImplTest {

    private static final Logger log = LoggerFactory.getLogger(DistributedForestImplTest.class);

    private DistributedForestImpl<MortonKey, LongEntityID, String> distributedForest;
    private Forest<MortonKey, LongEntityID, String> mockLocalForest;
    private DistributedGhostManager<MortonKey, LongEntityID, String> mockGhostManager;
    private ParallelBalancer.PartitionRegistry mockRegistry;

    @BeforeEach
    public void setup() {
        mockLocalForest = mock(Forest.class);
        mockGhostManager = mock(DistributedGhostManager.class);
        mockRegistry = mock(ParallelBalancer.PartitionRegistry.class);

        distributedForest = new DistributedForestImpl<>(
            mockLocalForest,
            mockGhostManager,
            mockRegistry,
            0,  // partition rank
            4   // total partitions
        );
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testGetLocalForest() {
        log.info("Testing getLocalForest()");
        var forest = distributedForest.getLocalForest();

        assertNotNull(forest, "Local forest should not be null");
        assertSame(mockLocalForest, forest, "Should return the same local forest instance");
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testGetGhostManager() {
        log.info("Testing getGhostManager()");
        var manager = distributedForest.getGhostManager();

        assertNotNull(manager, "Ghost manager should not be null");
        assertSame(mockGhostManager, manager, "Should return the same ghost manager instance");
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testGetPartitionRegistry() {
        log.info("Testing getPartitionRegistry()");
        var registry = distributedForest.getPartitionRegistry();

        assertNotNull(registry, "Partition registry should not be null");
        assertSame(mockRegistry, registry, "Should return the same registry instance");
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testGetPartitionRank() {
        log.info("Testing getPartitionRank()");
        assertEquals(0, distributedForest.getPartitionRank(), "Should return partition rank");
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testGetTotalPartitions() {
        log.info("Testing getTotalPartitions()");
        assertEquals(4, distributedForest.getTotalPartitions(), "Should return total partition count");
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testConstructorNullLocalForest() {
        log.info("Testing constructor with null local forest");
        assertThrows(NullPointerException.class, () -> {
            new DistributedForestImpl<>(null, mockGhostManager, mockRegistry, 0, 4);
        }, "Should throw NullPointerException for null local forest");
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testConstructorNullGhostManager() {
        log.info("Testing constructor with null ghost manager");
        assertThrows(NullPointerException.class, () -> {
            new DistributedForestImpl<>(mockLocalForest, null, mockRegistry, 0, 4);
        }, "Should throw NullPointerException for null ghost manager");
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testConstructorNullRegistry() {
        log.info("Testing constructor with null partition registry");
        assertThrows(NullPointerException.class, () -> {
            new DistributedForestImpl<>(mockLocalForest, mockGhostManager, null, 0, 4);
        }, "Should throw NullPointerException for null partition registry");
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testGetDistributedStats() {
        log.info("Testing getDistributedStats()");

        var stats = distributedForest.getDistributedStats();

        assertNotNull(stats, "Distributed stats should not be null");
        assertEquals(0, stats.partitionRank(), "Should have partition rank 0");
        assertEquals(4, stats.totalPartitions(), "Should have 4 total partitions");
        assertEquals(0L, stats.boundaryGhosts(), "Should have 0 boundary ghosts");
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void aRefinementRequestAsksEveryOtherPartitionAndTakesTheirGhosts() throws Exception {
        var layer = new GhostLayer<MortonKey, LongEntityID, String>(GhostType.FACES);
        when(mockGhostManager.getGhostLayer()).thenReturn(layer);
        var cell = new MortonKey(0L, (byte) 3);
        var finer = new MortonKey(0L, (byte) 4);
        layer.addGhostElement(ghost(cell, 1L, 2));
        var asked = new ArrayList<List<Object>>();
        var forest = distributedForest(1, (rank, tree, round, level, keys) -> {
            asked.add(List.of(rank, round, level, keys));
            return CompletableFuture.completedFuture(response(rank, rank == 2 ? List.of(ghost(finer, 1L, 2))
                                                                              : List.of()));
        });

        var responses = forest.submitRefinementRequest(cell, 3).get(60, TimeUnit.SECONDS);

        assertEquals(List.of(List.of(0, 1, 3, List.of(cell)), List.of(2, 1, 3, List.of(cell)),
                             List.of(3, 1, 3, List.of(cell))), asked);
        assertEquals(List.of(0, 2, 3), responses.stream().map(RefinementResponse::responderRank).toList());
        assertEquals(Set.of(ghost(finer, 1L, 2)), Set.copyOf(layer.getAllGhostElements()),
                     "the finer ghost takes the place of the coarse one");
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void aGhostTheOwnersAnswerNoLongerHasIsRetired() throws Exception {
        var layer = new GhostLayer<MortonKey, LongEntityID, String>(GhostType.FACES);
        when(mockGhostManager.getGhostLayer()).thenReturn(layer);
        var cell = new MortonKey(0L, (byte) 3);
        var finer = new MortonKey(0L, (byte) 4);
        var elsewhere = new MortonKey(Constants.calculateMortonIndex(new Point3f(1 << 20, 0, 0), (byte) 3), (byte) 3);
        layer.addGhostElement(ghost(cell, 1L, 2));      // gone from rank 2
        layer.addGhostElement(ghost(finer, 2L, 2));     // gone too, from below the asked cell
        layer.addGhostElement(ghost(cell, 3L, 2));      // still there
        layer.addGhostElement(ghost(elsewhere, 4L, 2)); // in a cell not asked about
        var forest = distributedForest(1, (rank, tree, round, level, keys) -> CompletableFuture.completedFuture(
        response(rank, rank == 2 ? List.of(ghost(cell, 3L, 2)) : List.of())));

        forest.submitRefinementRequest(cell, 3).get(60, TimeUnit.SECONDS);

        assertEquals(Set.of(ghost(cell, 3L, 2), ghost(elsewhere, 4L, 2)), Set.copyOf(layer.getAllGhostElements()),
                     "rank 2 holds only entity 3 in the asked cell; what it holds elsewhere it was not asked");
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void aGhostHeldAboveTheAskedCellStaysThoughTheAnswerPlacesTheEntityBelow() throws Exception {
        var layer = new GhostLayer<MortonKey, LongEntityID, String>(GhostType.FACES);
        when(mockGhostManager.getGhostLayer()).thenReturn(layer);
        var above = new MortonKey(0L, (byte) 3);
        var asked = new MortonKey(0L, (byte) 4);
        layer.addGhostElement(ghost(above, 1L, 2)); // the owner holds it here and in the asked cell
        var forest = distributedForest(1, (rank, tree, round, level, keys) -> CompletableFuture.completedFuture(
        response(rank, rank == 2 ? List.of(ghost(asked, 1L, 2)) : List.of())));

        forest.submitRefinementRequest(asked, 4).get(60, TimeUnit.SECONDS);

        assertEquals(Set.of(ghost(above, 1L, 2), ghost(asked, 1L, 2)), Set.copyOf(layer.getAllGhostElements()),
                     "the answer for the cell below says nothing of the cell above it");
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void anEmptyResponseRetiresNothing() throws Exception {
        var layer = new GhostLayer<MortonKey, LongEntityID, String>(GhostType.FACES);
        when(mockGhostManager.getGhostLayer()).thenReturn(layer);
        var cell = new MortonKey(0L, (byte) 3);
        layer.addGhostElement(ghost(cell, 1L, 0));
        var forest = distributedForest(1, (rank, tree, round, level, keys) -> CompletableFuture.completedFuture(
        RefinementResponse.empty()));

        forest.submitRefinementRequest(cell, 3).get(60, TimeUnit.SECONDS);

        assertEquals(Set.of(ghost(cell, 1L, 0)), Set.copyOf(layer.getAllGhostElements()));
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void aGhostThatArrivesAfterTheRequestIsSentStays() throws Exception {
        var layer = new GhostLayer<MortonKey, LongEntityID, String>(GhostType.FACES);
        when(mockGhostManager.getGhostLayer()).thenReturn(layer);
        var cell = new MortonKey(0L, (byte) 3);
        layer.addGhostElement(ghost(cell, 1L, 2));
        var forest = distributedForest(1, (rank, tree, round, level, keys) -> {
            if (rank == 2) {
                layer.addGhostElement(ghost(cell, 5L, 2)); // pushed while the request is out
            }
            return CompletableFuture.completedFuture(response(rank, List.of()));
        });

        forest.submitRefinementRequest(cell, 3).get(60, TimeUnit.SECONDS);

        assertEquals(Set.of(ghost(cell, 5L, 2)), Set.copyOf(layer.getAllGhostElements()));
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void aPartitionThatDoesNotAnswerFailsTheRequestAndTheOthersAreStillTaken() {
        var layer = new GhostLayer<MortonKey, LongEntityID, String>(GhostType.FACES);
        when(mockGhostManager.getGhostLayer()).thenReturn(layer);
        var cell = new MortonKey(0L, (byte) 3);
        var forest = distributedForest(0, (rank, tree, round, level, keys) -> rank == 1
        ? CompletableFuture.failedFuture(new IllegalStateException("unreachable"))
        : CompletableFuture.completedFuture(response(rank, List.of(ghost(cell, rank, rank)))));

        var request = forest.submitRefinementRequest(cell, 3);

        var thrown = assertThrows(ExecutionException.class, () -> request.get(60, TimeUnit.SECONDS));
        assertEquals("unreachable", thrown.getCause().getMessage());
        assertEquals(Set.of(ghost(cell, 2L, 2), ghost(cell, 3L, 3)), Set.copyOf(layer.getAllGhostElements()));
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void withoutAnExchangeARefinementRequestIsRefused() {
        assertThrows(IllegalStateException.class,
                     () -> distributedForest.submitRefinementRequest(new MortonKey(12345L, (byte) 5), 5));
    }

    private DistributedForestImpl<MortonKey, LongEntityID, String> distributedForest(
    int rank, RefinementExchange<MortonKey, LongEntityID, String> exchange) {
        return new DistributedForestImpl<>(mockLocalForest, mockGhostManager, mockRegistry, rank, 4, exchange);
    }

    private static RefinementResponse<MortonKey, LongEntityID, String> response(
    int responder, List<GhostElement<MortonKey, LongEntityID, String>> ghosts) {
        return RefinementResponse.ofAllHeld(0, responder, 0L, 1, ghosts, false, 0L);
    }

    private static GhostElement<MortonKey, LongEntityID, String> ghost(MortonKey key, long entity, int rank) {
        return new GhostElement<>(key, new LongEntityID(entity), "ghost", new Point3f(), rank, 0L);
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testMultiplePartitions() {
        log.info("Testing DistributedForest with multiple partitions");

        var forest2 = new DistributedForestImpl<>(
            mockLocalForest,
            mockGhostManager,
            mockRegistry,
            1,  // different partition
            4
        );

        assertEquals(1, forest2.getPartitionRank(), "Should have rank 1");
        assertEquals(4, forest2.getTotalPartitions(), "Should have 4 total partitions");

        log.info("Multiple partition test passed");
    }
}
