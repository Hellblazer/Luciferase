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

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * F4.1.5: Multi-Partition Integration Tests for Distributed Tree Balancing
 *
 * <p>Tests the parallel balancing algorithm across multiple partitions (P = 2, 4, 8, 16, 32). The number of rounds
 * follows the level difference to be balanced, not P.
 *
 * <p>Test matrix:
 * <ul>
 *   <li>Partitions: 2, 4, 8, 16, 32</li>
 *   <li>Entity distributions: Uniform, Skewed (80/20), Boundary-heavy</li>
 *   <li>Validates: rounds bounded by the level difference, 2:1 balance invariant, ghost exchange</li>
 * </ul>
 *
 * @author hal.hildebrand
 */
public class MultiPartitionIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(MultiPartitionIntegrationTest.class);

    /**
     * Levels between the two cells of each seam violation. Balancing takes one split fewer of the coarse cell, one a
     * round, then a round that finds nothing: as many rounds as levels.
     */
    private static final int LEVEL_DIFFERENCE = 3;

    private SequentialLongIDGenerator idGenerator;
    private MultiPartitionTestOrchestrator orchestrator;

    @ParameterizedTest(name = "Uniform distribution, {0} partitions")
    @ValueSource(ints = {2, 4, 8, 16, 32})
    public void testUniformDistribution(int partitionCount) {
        log.info("Testing uniform distribution with {} partitions", partitionCount);
        orchestrator = new MultiPartitionTestOrchestrator(partitionCount);

        assertBalances(1000, MultiPartitionTestOrchestrator.EntityDistributionPattern.UNIFORM);
    }

    @ParameterizedTest(name = "Skewed 80/20 distribution, {0} partitions")
    @ValueSource(ints = {2, 4, 8, 16, 32})
    public void testSkewedDistribution(int partitionCount) {
        log.info("Testing skewed 80/20 distribution with {} partitions", partitionCount);
        orchestrator = new MultiPartitionTestOrchestrator(partitionCount);

        assertBalances(800, MultiPartitionTestOrchestrator.EntityDistributionPattern.SKEWED_80_20);
    }

    @ParameterizedTest(name = "Boundary-heavy distribution, {0} partitions")
    @ValueSource(ints = {2, 4, 8, 16, 32})
    public void testBoundaryHeavyDistribution(int partitionCount) {
        log.info("Testing boundary-heavy distribution with {} partitions", partitionCount);
        orchestrator = new MultiPartitionTestOrchestrator(partitionCount);

        assertBalances(900, MultiPartitionTestOrchestrator.EntityDistributionPattern.BOUNDARY_HEAVY);
    }

    @ParameterizedTest(name = "Refinement rounds bounded by the level difference, {0} partitions")
    @ValueSource(ints = {2, 4, 8, 16, 32})
    public void testRoundsBoundedByLevelDifference(int partitionCount) {
        setup(partitionCount, 1000, MultiPartitionTestOrchestrator.EntityDistributionPattern.UNIFORM);

        var balancingResult = orchestrator.executeBalancing();

        assertTrue(balancingResult.successful(), balancingResult.failures().toString());
        assertEquals(LEVEL_DIFFERENCE, balancingResult.refinementRounds(), "whatever the number of partitions");
    }

    @ParameterizedTest(name = "2:1 balance invariant, {0} partitions")
    @ValueSource(ints = {2, 4, 8, 16, 32})
    public void testTwoToOneInvariant(int partitionCount) {
        log.info("Testing 2:1 balance invariant with {} partitions", partitionCount);
        setup(partitionCount, 1000, MultiPartitionTestOrchestrator.EntityDistributionPattern.UNIFORM);
        var before = orchestrator.validateFinalState();
        assertEquals(partitionCount - 1, before.violations().size(), "one a seam: " + before.violations());

        orchestrator.executeBalancing();
        var validationResult = orchestrator.validateFinalState();

        assertEquals(List.of(), validationResult.violations());
    }

    @ParameterizedTest(name = "Ghost exchange tracking, {0} partitions")
    @ValueSource(ints = {2, 4, 8, 16, 32})
    public void testGhostExchange(int partitionCount) {
        log.info("Testing ghost exchange with {} partitions", partitionCount);
        orchestrator = new MultiPartitionTestOrchestrator(partitionCount);

        orchestrator.setupPartitions(1000, MultiPartitionTestOrchestrator.EntityDistributionPattern.BOUNDARY_HEAVY);
        orchestrator.executeBalancing();
        var tracker = orchestrator.getGhostTracker();

        // Counted from the positions alone. A partition owns a slab of the 256 columns of level-8 cells along x and
        // publishes its entities in the columns that face another slab; it fetches what each neighbour published.
        var positions = new TestEntityDistributor(partitionCount, 12345L).generateBoundaryHeavyDistribution(1000);
        var published = new int[partitionCount];
        for (var rankPositions : positions.values()) {
            for (var position : rankPositions) {
                var column = (int) (position.x / 8192);
                var slab = column * partitionCount / 256;
                var faces = column > 0 && (column - 1) * partitionCount / 256 != slab
                || column < 255 && (column + 1) * partitionCount / 256 != slab;
                if (faces) {
                    published[slab]++;
                }
            }
        }
        var extracted = 0;
        var exchanged = 0;
        for (int rank = 0; rank < partitionCount; rank++) {
            extracted += published[rank];
            exchanged += published[rank] * (rank == 0 || rank == partitionCount - 1 ? 1 : 2);
        }

        assertTrue(extracted > 0, "the distribution puts entities on the seams");
        assertEquals(extracted, tracker.getTotalGhostsExtracted());
        assertEquals(exchanged, tracker.getTotalGhostsExchanged());
        assertEquals(2 * (partitionCount - 1), tracker.getAllExchanges().size(), "one per neighbour, each way");
        for (var exchange : tracker.getAllExchanges()) {
            assertEquals(1, Math.abs(exchange.sourceRank() - exchange.targetRank()));
            assertEquals(published[exchange.sourceRank()], exchange.ghostCount(), exchange.toString());
        }
    }

    @ParameterizedTest(name = "Entity relocation correctness, {0} partitions")
    @ValueSource(ints = {2, 4, 8, 16, 32})
    public void testEntityRelocation(int partitionCount) {
        log.info("Testing entity relocation with {} partitions", partitionCount);
        orchestrator = new MultiPartitionTestOrchestrator(partitionCount);

        setup(partitionCount, 800, MultiPartitionTestOrchestrator.EntityDistributionPattern.UNIFORM);
        var before = orchestrator.entityLevels();

        orchestrator.executeBalancing();

        var after = orchestrator.entityLevels();
        var relocated = new ArrayList<LongEntityID>();
        for (int rank = 0; rank < partitionCount; rank++) {
            assertEquals(before.get(rank).keySet(), after.get(rank).keySet(), "partition " + rank + " keeps its own");
            for (var held : after.get(rank).entrySet()) {
                if (!held.getValue().equals(before.get(rank).get(held.getKey()))) {
                    relocated.add(held.getKey());
                }
            }
        }
        // Only the entity of each coarse seam cell moves, down one level for each split of its cell
        var coarse = orchestrator.getSeamViolations();
        assertEquals(coarse.stream().map(MultiPartitionTestOrchestrator.SeamViolation::coarse).collect(Collectors.toSet()),
                     Set.copyOf(relocated));
        assertEquals(coarse.size(), relocated.size());
        for (var seam : coarse) {
            assertEquals(orchestrator.getLevel() + LEVEL_DIFFERENCE - 1,
                         after.get(seam.coarseRank()).get(seam.coarse()).intValue());
        }
        // and each cell holds its position
        assertEquals(List.of(), orchestrator.validateFinalState().violations());
    }

    @ParameterizedTest(name = "Barrier synchronization, {0} partitions")
    @ValueSource(ints = {2, 4, 8, 16, 32})
    public void testBarrierSynchronization(int partitionCount) {
        log.info("Testing barrier synchronization with {} partitions", partitionCount);
        orchestrator = new MultiPartitionTestOrchestrator(partitionCount);

        var registry = orchestrator.getPartitionRegistry();
        assertEquals(partitionCount, registry.getPartitionCount(), "Registry should have correct partition count");
    }

    @ParameterizedTest(name = "Partition registry coordination, {0} partitions")
    @ValueSource(ints = {2, 4, 8, 16, 32})
    public void testPartitionRegistry(int partitionCount) {
        log.info("Testing partition registry with {} partitions", partitionCount);
        orchestrator = new MultiPartitionTestOrchestrator(partitionCount);

        var registry = orchestrator.getPartitionRegistry();
        assertNotNull(registry, "Partition registry should not be null");
        assertEquals(partitionCount, registry.getPartitionCount());
        assertEquals(0, registry.getCurrentRound());
    }

    @ParameterizedTest(name = "Balance convergence validation, {0} partitions")
    @ValueSource(ints = {2, 4, 8, 16, 32})
    public void testBalanceConvergence(int partitionCount) {
        log.info("Testing balance convergence with {} partitions", partitionCount);
        orchestrator = new MultiPartitionTestOrchestrator(partitionCount);

        setup(partitionCount, 1000, MultiPartitionTestOrchestrator.EntityDistributionPattern.UNIFORM);

        var balancingResult = orchestrator.executeBalancing();

        assertTrue(balancingResult.successful(), balancingResult.failures().toString());
        assertEquals((LEVEL_DIFFERENCE - 1) * (partitionCount - 1), balancingResult.totalModifications());
        assertEquals(List.of(), orchestrator.validateFinalState().violations());

        // It converged: balancing again changes nothing, and takes only the two rounds a balanced forest takes
        var again = orchestrator.executeBalancing();
        assertTrue(again.successful(), again.failures().toString());
        assertEquals(0, again.totalModifications());
        assertEquals(2, again.refinementRounds());
    }

    @ParameterizedTest(name = "Load distribution validation, {0} partitions")
    @ValueSource(ints = {2, 4, 8, 16, 32})
    public void testLoadDistribution(int partitionCount) {
        log.info("Testing load distribution with {} partitions", partitionCount);
        orchestrator = new MultiPartitionTestOrchestrator(partitionCount);

        orchestrator.setupPartitions(1000, MultiPartitionTestOrchestrator.EntityDistributionPattern.UNIFORM);
        orchestrator.executeBalancing();
        var validationResult = orchestrator.validateFinalState();

        assertTrue(validationResult.valid(), "Load should be distributed correctly");
    }

    @ParameterizedTest(name = "Empty partition handling, {0} partitions")
    @ValueSource(ints = {2, 4, 8, 16, 32})
    public void testEmptyPartitionHandling(int partitionCount) {
        log.info("Testing empty partition handling with {} partitions", partitionCount);
        orchestrator = new MultiPartitionTestOrchestrator(partitionCount);

        // Setup with very few entities to test empty partition handling
        orchestrator.setupPartitions(2, MultiPartitionTestOrchestrator.EntityDistributionPattern.UNIFORM);
        var balancingResult = orchestrator.executeBalancing();

        assertTrue(balancingResult.successful(), "Should handle empty partitions gracefully");
    }

    @ParameterizedTest(name = "Cross-partition entity ownership, {0} partitions")
    @ValueSource(ints = {2, 4, 8, 16, 32})
    public void testCrossPartitionOwnership(int partitionCount) {
        log.info("Testing cross-partition entity ownership with {} partitions", partitionCount);
        orchestrator = new MultiPartitionTestOrchestrator(partitionCount);

        orchestrator.setupPartitions(1000, MultiPartitionTestOrchestrator.EntityDistributionPattern.BOUNDARY_HEAVY);
        orchestrator.executeBalancing();
        var validationResult = orchestrator.validateFinalState();

        assertTrue(validationResult.valid(), "Ghost boundaries should be correctly owned");
    }

    @ParameterizedTest(name = "Scalability with increasing partitions, {0} partitions")
    @ValueSource(ints = {2, 4, 8, 16, 32})
    public void testScalability(int partitionCount) {
        log.info("Testing scalability with {} partitions", partitionCount);
        orchestrator = new MultiPartitionTestOrchestrator(partitionCount);

        setup(partitionCount, 1000, MultiPartitionTestOrchestrator.EntityDistributionPattern.UNIFORM);

        var balancingResult = orchestrator.executeBalancing();

        assertTrue(balancingResult.successful(), balancingResult.failures().toString());
        // The rounds do not grow with P; the splits grow with the seams
        assertEquals(LEVEL_DIFFERENCE, balancingResult.refinementRounds());
        assertEquals((LEVEL_DIFFERENCE - 1) * (partitionCount - 1), balancingResult.totalModifications());
        assertEquals(1000 + 2 * (partitionCount - 1),
                     orchestrator.entityLevels().stream().mapToInt(Map::size).sum(), "no entity gained or lost");
        assertEquals(List.of(), orchestrator.validateFinalState().violations());
    }

    private void setup(int partitionCount, int entities,
                       MultiPartitionTestOrchestrator.EntityDistributionPattern distribution) {
        orchestrator = new MultiPartitionTestOrchestrator(partitionCount);
        orchestrator.setupPartitions(entities, distribution);
        orchestrator.addSeamViolations(LEVEL_DIFFERENCE);
    }

    /** Balance {@code orchestrator}'s partitions, filled and given their seam violations here. */
    private void assertBalances(int entities, MultiPartitionTestOrchestrator.EntityDistributionPattern distribution) {
        orchestrator.setupPartitions(entities, distribution);
        orchestrator.addSeamViolations(LEVEL_DIFFERENCE);
        var partitionCount = orchestrator.getPartitionRegistry().getPartitionCount();

        var balancingResult = orchestrator.executeBalancing();

        assertTrue(balancingResult.successful(), balancingResult.failures().toString());
        assertEquals(LEVEL_DIFFERENCE, balancingResult.refinementRounds());
        assertEquals((LEVEL_DIFFERENCE - 1) * (partitionCount - 1), balancingResult.totalModifications());
        assertEquals(List.of(), orchestrator.validateFinalState().violations());
    }
}
