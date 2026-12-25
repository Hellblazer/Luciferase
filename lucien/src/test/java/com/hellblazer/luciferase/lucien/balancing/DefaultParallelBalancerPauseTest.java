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

package com.hellblazer.luciferase.lucien.balancing;

import com.hellblazer.luciferase.lucien.balancing.ParallelBalancer.PartitionRegistry;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for DefaultParallelBalancer pause/resume mechanism (Phase A.1, Modification #2).
 * <p>
 * Tests the new pauseCrossPartitionBalance() and resumeCrossPartitionBalance() methods
 * that control cross-partition balancing during recovery operations.
 *
 * @author Hal Hildebrand
 */
class DefaultParallelBalancerPauseTest {

    private DefaultParallelBalancer<?, ?, ?> balancer;
    private PartitionRegistry mockRegistry;

    @BeforeEach
    void setUp() {
        // Create balancer with default configuration
        var config = BalanceConfiguration.defaultConfig();
        balancer = new DefaultParallelBalancer<>(config);

        // Mock partition registry
        mockRegistry = Mockito.mock(PartitionRegistry.class);
        Mockito.when(mockRegistry.getCurrentPartitionId()).thenReturn(0);
        Mockito.when(mockRegistry.getPartitionCount()).thenReturn(4);
    }

    /**
     * Test that pauseCrossPartitionBalance() prevents cross-partition operations.
     * <p>
     * Expected behavior: When paused, crossPartitionBalance() should return
     * immediately without performing balance operations, and over more than one
     * partition say that it was skipped.
     */
    @Test
    void testPauseCrossPartitionBalanceSkipsOperations() {
        // Pause cross-partition balance
        balancer.pauseCrossPartitionBalance();

        var result = balancer.crossPartitionBalance(mockRegistry);

        // Verify: skipped, and four partitions were not compared, so it is not a success
        assertSkipped(result);

        // Verify metrics show that operation was skipped (0 rounds)
        var metrics = balancer.getMetrics();
        assertEquals(0, metrics.roundCount(),
                    "Should have 0 rounds when paused");
    }

    /**
     * Test that resumeCrossPartitionBalance() re-enables operations.
     * <p>
     * Expected behavior: After resume, crossPartitionBalance() should
     * execute normally (or at least attempt to).
     */
    @Test
    void testResumeCrossPartitionBalanceEnablesOperations() {
        // First pause
        balancer.pauseCrossPartitionBalance();

        // Verify paused state by calling crossPartitionBalance
        var pausedResult = balancer.crossPartitionBalance(mockRegistry);
        assertSkipped(pausedResult);

        // Now resume
        balancer.resumeCrossPartitionBalance();

        // Call crossPartitionBalance again - should now execute
        var resumedResult = balancer.crossPartitionBalance(mockRegistry);

        assertNotSkipped(resumedResult);
    }

    @Test
    @SuppressWarnings("unchecked")
    void aPausedBalanceOverMoreThanOnePartitionSaysNothingWasBalanced() {
        var typed = new DefaultParallelBalancer<MortonKey, LongEntityID, String>(BalanceConfiguration.defaultConfig());
        ParallelBalancer.DistributedForest<MortonKey, LongEntityID, String> forest =
        Mockito.mock(ParallelBalancer.DistributedForest.class);
        Mockito.when(forest.getPartitionRegistry()).thenReturn(mockRegistry);
        typed.pauseCrossPartitionBalance();

        var result = typed.balance(forest);

        assertSkipped(result);
        assertTrue(result.message().contains("nothing was balanced"), result.message());
        Mockito.verify(forest, Mockito.never()).getLocalForest();
    }

    /** With one partition there is no boundary that a skipped balance leaves uncompared. */
    @Test
    @SuppressWarnings("unchecked")
    void aPausedBalanceOfOnePartitionSucceeds() {
        Mockito.when(mockRegistry.getPartitionCount()).thenReturn(1);
        var typed = new DefaultParallelBalancer<MortonKey, LongEntityID, String>(BalanceConfiguration.defaultConfig());
        ParallelBalancer.DistributedForest<MortonKey, LongEntityID, String> forest =
        Mockito.mock(ParallelBalancer.DistributedForest.class);
        Mockito.when(forest.getPartitionRegistry()).thenReturn(mockRegistry);
        typed.pauseCrossPartitionBalance();

        var whole = typed.balance(forest);
        var phase = typed.crossPartitionBalance(mockRegistry);

        assertTrue(whole.successful(), whole.message());
        assertTrue(phase.successful(), phase.message());
        assertEquals(0, typed.getMetrics().roundCount());
    }

    private static void assertSkipped(BalanceResult result) {
        assertFalse(result.successful(), result.message());
        assertTrue(result.message().contains("skipped while paused"), result.message());
        assertEquals(0, result.refinementsApplied(), "Should apply 0 refinements when paused");
    }

    /**
     * The call was not skipped as a paused one is: it reached the refinement, which for four partitions and no
     * exchange says that it did not run. (These calls used to report success without comparing anything.)
     */
    private static void assertNotSkipped(BalanceResult result) {
        assertFalse(result.successful(), result.message());
        assertTrue(result.message().contains("no refinement exchange is configured"), result.message());
    }

    /**
     * Test pause/resume cycle during concurrent operations.
     * <p>
     * Expected behavior: Pause should be thread-safe and prevent
     * concurrent cross-partition balance attempts.
     */
    @Test
    void testPauseDuringRecoveryPreventsConcurrency() {
        // Pause before any operations
        balancer.pauseCrossPartitionBalance();

        // Simulate multiple concurrent calls (during recovery)
        var result1 = balancer.crossPartitionBalance(mockRegistry);
        var result2 = balancer.crossPartitionBalance(mockRegistry);
        var result3 = balancer.crossPartitionBalance(mockRegistry);

        // All should return immediately without doing work
        assertSkipped(result1);
        assertSkipped(result2);
        assertSkipped(result3);

        // Resume and verify operation resumes
        balancer.resumeCrossPartitionBalance();
        var resultAfterResume = balancer.crossPartitionBalance(mockRegistry);

        assertNotSkipped(resultAfterResume);
    }

    /**
     * Test that pause/resume works in multiple cycles.
     */
    @Test
    void testMultiplePauseResumeCycles() {
        // Initial state: not paused, operation should proceed
        var result1 = balancer.crossPartitionBalance(mockRegistry);
        assertNotSkipped(result1);

        // Pause
        balancer.pauseCrossPartitionBalance();
        var result2 = balancer.crossPartitionBalance(mockRegistry);
        assertSkipped(result2);

        // Resume
        balancer.resumeCrossPartitionBalance();
        var result3 = balancer.crossPartitionBalance(mockRegistry);
        assertNotSkipped(result3);

        // Pause again
        balancer.pauseCrossPartitionBalance();
        var result4 = balancer.crossPartitionBalance(mockRegistry);
        assertSkipped(result4);

        // Resume again
        balancer.resumeCrossPartitionBalance();
        var result5 = balancer.crossPartitionBalance(mockRegistry);
        assertNotSkipped(result5);
    }
}
