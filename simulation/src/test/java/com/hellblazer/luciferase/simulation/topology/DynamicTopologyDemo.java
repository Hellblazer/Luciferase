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

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.TetreeBubbleGrid;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import com.hellblazer.luciferase.simulation.distributed.integration.EntityAccountant;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Walk-through of dynamic topology on a partition grid: an overcrowded leaf splits into its 8 Bey
 * children, a complete sibling set collapses back into its parent, and an arbitrary two-bubble merge
 * stays rejected. Each step asserts its outcome, so a split or collapse that fails fails the test.
 * <p>
 * The grid is a partition ({@code createBubbles(int, WorldBounds, long)}), the only kind a split can run
 * on; a legacy nested grid holds parent and children together and every split on it fails. Run with
 * {@code mvn test -pl simulation -Dtest=DynamicTopologyDemo}. The name does not end in {@code Test}, so
 * no CI batch runs it; the same split and collapse are asserted in CI by
 * {@code TopologyExecutorSplitTest} and {@code PredatorPreyGridSimulationTest}.
 *
 * @author hal.hildebrand
 */
class DynamicTopologyDemo {
    private static final TestClock   CLOCK = new TestClock(1_000L); // determinism mandate (Luciferase-jc1kh)
    private static final WorldBounds WORLD = new WorldBounds(0f, 100f);

    private TetreeBubbleGrid grid;
    private EntityAccountant accountant;
    private TopologyExecutor executor;
    private final Random     random = new Random(0x5EEDL);

    private void setUp() {
        grid       = new TetreeBubbleGrid((byte) 21);
        grid.createBubbles(1, WORLD, 10L);
        accountant = new EntityAccountant();
        executor   = new TopologyExecutor(grid, accountant, new TopologyMetrics());
    }

    @Test
    void demonstrateDynamicEvolution() {
        System.out.println("=== Dynamic Topology Evolution Demo ===\n");
        setUp();

        System.out.println("Phase 1: Initial Setup");
        var cells = new ArrayList<>(grid.getAllBubbles());
        System.out.println("Partition grid: " + cells.size() + " cells at level " + grid.getBaseLevel());
        var crowded1 = cells.get(0);
        var crowded2 = cells.get(1);
        var sparse   = cells.get(2);
        populate(crowded1, 400);
        populate(crowded2, 380);
        populate(sparse, 12);
        int total = totalEntities();
        assertEquals(792, total);
        printMetrics("Initial");

        System.out.println("\nPhase 2: Split overcrowded cell");
        int cellsBefore = grid.getBubbleCount();
        var key1 = grid.getKeyForBubble(crowded1.id());
        split(crowded1);
        assertEquals(cellsBefore + 7, grid.getBubbleCount(), "a Bey split replaces 1 leaf with 8");
        assertNull(grid.getBubbleById(crowded1.id()), "the split source is gone");
        assertEquals(total, totalEntities(), "split must conserve entities");
        printMetrics("After first split");

        System.out.println("\nPhase 3: Split a second overcrowded cell");
        split(crowded2);
        assertEquals(cellsBefore + 14, grid.getBubbleCount());
        assertEquals(total, totalEntities());
        printMetrics("After second split");

        System.out.println("\nPhase 4: Collapse the first cell's 8 children back into their parent");
        var anchor = grid.getBubble(Tet.tetrahedron(key1).geometricSubdivide()[0].tmIndex());
        assertNotNull(anchor, "the first child of the split cell must be a registered leaf");
        var collapse = executor.execute(new CollapseProposal(UUID.randomUUID(), anchor.id(),
                                                             DigestAlgorithm.DEFAULT.getOrigin(),
                                                             CLOCK.currentTimeMillis()));
        System.out.println("Collapse result: " + (collapse.success() ? "SUCCESS" : "FAILED") + " - " + collapse.message());
        assertTrue(collapse.success(), "sibling collapse must succeed: " + collapse.message());
        assertEquals(cellsBefore + 7, grid.getBubbleCount(), "a collapse replaces 8 leaves with 1");
        assertTrue(grid.containsBubble(key1), "the parent leaf is registered again");
        assertEquals(total, totalEntities(), "collapse must conserve entities");
        printMetrics("After collapse");

        System.out.println("\nPhase 5: An arbitrary two-bubble merge stays rejected (RDR-018 AC-4)");
        var neighbours = grid.getNeighbors(sparse.id());
        assertFalse(neighbours.isEmpty());
        var merge = executor.execute(new MergeProposal(UUID.randomUUID(), sparse.id(), neighbours.iterator().next(),
                                                       DigestAlgorithm.DEFAULT.getOrigin(),
                                                       CLOCK.currentTimeMillis()));
        System.out.println("Merge result: " + (merge.success() ? "SUCCESS" : "REJECTED") + " - " + merge.message());
        assertFalse(merge.success(), "MergeProposal must be rejected; CollapseProposal is the merge");
        assertEquals(total, totalEntities());

        var validation = accountant.validate();
        System.out.println("\nEntity conservation: " + (validation.success() ? "PASS" : "FAIL"));
        assertTrue(validation.success(), "entity conservation must hold");
    }

    @Test
    void demonstrateRapidGrowth() {
        System.out.println("\n=== Rapid Growth Scenario ===\n");
        setUp();

        var cells = new ArrayList<>(grid.getAllBubbles()).subList(0, 4);
        for (var cell : cells) {
            populate(cell, 300);
        }
        int total = totalEntities();
        int cellsBefore = grid.getBubbleCount();

        int splits = 0;
        for (var cell : cells) {
            if (accountant.entitiesInBubble(cell.id()).size() > 250) {
                split(cell);
                splits++;
            }
        }

        assertEquals(4, splits, "every overcrowded cell must split");
        assertEquals(cellsBefore + 7 * splits, grid.getBubbleCount());
        assertEquals(total, totalEntities());
        assertTrue(accountant.validate().success());
        System.out.println("Split " + splits + " cells: " + cellsBefore + " -> " + grid.getBubbleCount() + " bubbles");
    }

    // Helpers

    /** Splits {@code bubble} through the public executor and asserts that it succeeded. */
    private void split(EnhancedBubble bubble) {
        var result = executor.execute(new SplitProposal(UUID.randomUUID(), bubble.id(),
                                                        new SplitPlane(new Point3f(1f, 0f, 0f), 0f),
                                                        DigestAlgorithm.DEFAULT.getOrigin(),
                                                        CLOCK.currentTimeMillis()));
        System.out.println("Split result: " + (result.success() ? "SUCCESS" : "FAILED") + " - " + result.message());
        assertTrue(result.success(), "split must succeed: " + result.message());
        assertEquals(result.entitiesBefore(), result.entitiesAfter());
    }

    /** Adds {@code count} seeded points strictly inside the bubble's own cell and registers them. */
    private void populate(EnhancedBubble bubble, int count) {
        var cell = Tet.tetrahedron(grid.getKeyForBubble(bubble.id()));
        var v = cell.coordinates();
        for (int i = 0; i < count; i++) {
            var w = new double[4];
            double sum = 0;
            for (int k = 0; k < 4; k++) {
                w[k] = 0.05 + random.nextDouble();
                sum += w[k];
            }
            double x = 0, y = 0, z = 0;
            for (int k = 0; k < 4; k++) {
                x += w[k] / sum * v[k].x;
                y += w[k] / sum * v[k].y;
                z += w[k] / sum * v[k].z;
            }
            var id = new UUID(random.nextLong(), random.nextLong());
            bubble.addEntity(id.toString(), new Point3f((float) x, (float) y, (float) z), null);
            accountant.register(bubble.id(), id);
        }
    }

    private void printMetrics(String phase) {
        List<Integer> counts = new ArrayList<>(accountant.getDistribution().values());
        System.out.println("--- " + phase + ": " + grid.getBubbleCount() + " bubbles, " + totalEntities()
                           + " entities, max per bubble " + counts.stream().mapToInt(Integer::intValue).max().orElse(0));
    }

    private int totalEntities() {
        return accountant.getDistribution().values().stream().mapToInt(Integer::intValue).sum();
    }
}
