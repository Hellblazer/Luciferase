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

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * F4.1.5: Scaling Validation Tests for Distributed Tree Balancing
 *
 * <p>Large partition counts (100, 1000), each partition balancing on a thread of its own, with a 2:1 violation on every
 * seam. The number of rounds follows the level difference of the violations, not the number of partitions.
 *
 * <p>The {@code @Timeout}s are hang guards, not speed bounds.
 *
 * @author hal.hildebrand
 */
public class ScalingValidationTest {

    /** Levels between the two cells of each seam violation, and so the rounds a balance takes. */
    private static final int LEVEL_DIFFERENCE = 3;

    @ParameterizedTest(name = "Scaling test with {0} partitions")
    @ValueSource(ints = {100})
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testScalingTo100Partitions(int partitionCount) {
        assertBalances(partitionCount, 5000);
    }

    @ParameterizedTest(name = "Extreme scaling test with {0} partitions")
    @ValueSource(ints = {1000})
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    public void testScalingTo1000Partitions(int partitionCount) {
        assertBalances(partitionCount, 10000);
    }

    @ParameterizedTest(name = "Rounds do not grow with P: {0} partitions")
    @ValueSource(ints = {2, 4, 8, 100, 1000})
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    public void testOLogPComplexity(int partitionCount) {
        assertBalances(partitionCount, Math.max(partitionCount * 2, 100));
    }

    private static void assertBalances(int partitionCount, int entityCount) {
        var orchestrator = new MultiPartitionTestOrchestrator(partitionCount);
        orchestrator.setupPartitions(entityCount, MultiPartitionTestOrchestrator.EntityDistributionPattern.UNIFORM);
        orchestrator.addSeamViolations(LEVEL_DIFFERENCE);

        var balancingResult = orchestrator.executeBalancing();

        assertTrue(balancingResult.successful(), balancingResult.failures().toString());
        assertEquals(LEVEL_DIFFERENCE, balancingResult.refinementRounds());
        assertEquals((LEVEL_DIFFERENCE - 1) * (partitionCount - 1), balancingResult.totalModifications());
        assertEquals(List.of(), orchestrator.validateFinalState().violations());
    }
}
