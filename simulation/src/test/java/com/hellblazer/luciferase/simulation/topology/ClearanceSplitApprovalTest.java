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
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.TetreeBubbleGrid;
import com.hellblazer.luciferase.simulation.distributed.integration.EntityAccountant;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * RDR-024 step 4 (Luciferase-rfxk9.9), Test Plan scenario 8, split half: a split whose children would have a
 * clearance at or below R_max is refused where the split executes, counted, and leaves the grid and the
 * entities as they were. The base leaves are level 12 (edge 512, clearance 295.6); their children are level 13
 * (edge 256, clearance 147.8) and theirs level 14 (edge 128, clearance 73.9).
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)  // a hang guard, not a performance bound
class ClearanceSplitApprovalTest {

    private static final int ENTITIES = 48;

    private TetreeBubbleGrid grid;
    private EntityAccountant accountant;
    private TopologyMetrics metrics;
    private TopologyExecutor executor;
    private EnhancedBubble source;
    private final Random rnd = new Random(0x4C1EA5L);

    @BeforeEach
    void setUp() {
        grid = new TetreeBubbleGrid((byte) 21);
        grid.createOneCubeBubbles(512f, 10L);
        accountant = new EntityAccountant();
        metrics = new TopologyMetrics();
        executor = new TopologyExecutor(grid, accountant, metrics);
        source = grid.getBubblesWithKeys().values().iterator().next();
        populate(source, ENTITIES);
    }

    @AfterEach
    void tearDown() {
        for (var bubble : new ArrayList<>(grid.getAllBubbles())) {
            bubble.close();
        }
    }

    /** R_max equal to the children's clearance: refused, counted, grid and entities unchanged. */
    @Test
    void aSplitWhoseChildrenHaveExactlyTheClearanceIsRefusedAndLeavesEverythingAsItWas() {
        float childClearance = Clearance.ofEdge(256f);
        executor = executorWith(childClearance);
        var before = layout();
        var recordsBefore = records(source);

        var result = executor.execute(splitProposal(source));

        assertFalse(result.success(), "equal must fail: the bound is strict");
        assertTrue(result.message().contains(Float.toString(childClearance)), "the clearance is named: " + result.message());
        assertTrue(result.message().contains("R_max"), result.message());
        assertEquals(before, layout(), "the grid is unchanged");
        assertSame(source, grid.getBubbleById(source.id()));
        assertEquals(recordsBefore, records(source), "the source holds every record as before");
        assertEquals(ENTITIES, accountant.entitiesInBubble(source.id()).size());
        assertTrue(accountant.validate().success());
        assertEquals(ENTITIES, totalEntities());
        assertEquals(1L, metrics.splitsRefusedByClearance());
        assertEquals(1L, metrics.getSplitMetrics().failuresByReason().get(TopologyMetrics.SPLIT_REFUSED_CLEARANCE));
        assertEquals(1L, metrics.getMetrics().get("topology_splits_refused_clearance_total"));
    }

    /** Both numbers appear in the refusal: R_max and the children's clearance. */
    @Test
    void theRefusalNamesBothNumbers() {
        executor = executorWith(200f);

        var result = executor.execute(splitProposal(source));

        assertFalse(result.success());
        assertTrue(result.message().contains("200.0"), result.message());
        assertTrue(result.message().contains(Float.toString(Clearance.ofEdge(256f))), result.message());
    }

    /** R_max just below the children's clearance: the split goes through and nothing is counted. */
    @Test
    void aSplitWhoseChildrenHaveJustMoreThanRMaxIsAccepted() {
        executor = executorWith(Math.nextDown(Clearance.ofEdge(256f)));

        var result = executor.execute(splitProposal(source));

        assertTrue(result.success(), result.message());
        assertNull(grid.getBubbleById(source.id()));
        assertEquals(6 + 7, grid.getBubbleCount());
        assertEquals(ENTITIES, totalEntities());
        assertEquals(0L, metrics.splitsRefusedByClearance());
    }

    /** No sensing radius configured (the default, R_max 0): every split is approved as before. */
    @Test
    void withoutARadiusEverySplitIsApproved() {
        assertEquals(0f, executor.maxSensingRadius());

        var result = executor.execute(splitProposal(source));

        assertTrue(result.success(), result.message());
        assertEquals(0L, metrics.splitsRefusedByClearance());
    }

    /** A split can be fine and the split of its child not: the second is refused and counted, the first stands. */
    @Test
    void theSplitOfAChildIsRefusedWhenOnlyTheFirstLevelClears() {
        executor = executorWith(100f);   // below 147.8 (level 13), above 73.9 (level 14)
        assertTrue(executor.execute(splitProposal(source)).success());
        var child = grid.getAllBubbles().stream().filter(b -> accountant.entitiesInBubble(b.id()).size() > 0)
                        .findFirst().orElseThrow();
        var before = layout();
        var recordsBefore = records(child);
        int total = totalEntities();

        var result = executor.execute(splitProposal(child));

        assertFalse(result.success());
        assertTrue(result.message().contains("100.0"), result.message());
        assertTrue(result.message().contains(Float.toString(Clearance.ofEdge(128f))), result.message());
        assertEquals(before, layout());
        assertEquals(recordsBefore, records(child));
        assertEquals(total, totalEntities());
        assertTrue(accountant.validate().success());
        assertEquals(1L, metrics.splitsRefusedByClearance());
    }

    /** A second refusal is a second count: the counter is cumulative. */
    @Test
    void everyRefusalIsCounted() {
        executor = executorWith(200f);   // below the base leaves' 295.6, above the children's 147.8
        executor.execute(splitProposal(source));
        executor.execute(splitProposal(source));
        assertEquals(2L, metrics.splitsRefusedByClearance());
    }

    /** The check is in the splitter, so a caller that runs a splitter without the executor is covered too. */
    @Test
    void aSplitterRunDirectlyRefusesToo() {
        var splitter = new BubbleSplitter(grid, accountant, executor, metrics, Clearance.ofEdge(256f));
        var before = layout();

        var result = splitter.execute(splitProposal(source));

        assertFalse(result.success());
        assertTrue(result.stateRestored(), "nothing was changed, so a caller must not replay a snapshot");
        assertEquals(before, layout());
        assertEquals(ENTITIES, source.entityCount());
        assertEquals(1L, metrics.splitsRefusedByClearance());

        var lenient = new BubbleSplitter(grid, accountant, executor, metrics, Math.nextDown(Clearance.ofEdge(256f)));
        assertTrue(lenient.execute(splitProposal(source)).success());
        assertEquals(1L, metrics.splitsRefusedByClearance(), "an accepted split is not counted");
    }

    /** A radius that is NaN or negative is not accepted as the limit, by either constructor. */
    @Test
    void theLimitMustBeZeroOrPositive() {
        assertThrows(IllegalArgumentException.class, () -> new TopologyExecutor(grid, accountant, metrics, Float.NaN));
        assertThrows(IllegalArgumentException.class, () -> new TopologyExecutor(grid, accountant, metrics, -1f));
        assertThrows(IllegalArgumentException.class,
                     () -> new BubbleSplitter(grid, accountant, executor, metrics, -0.5f));
        assertThrows(IllegalArgumentException.class,
                     () -> new BubbleSplitter(grid, accountant, executor, metrics, Float.NaN));
        assertEquals(0f, executor.maxSensingRadius());
        assertEquals(0f, new BubbleSplitter(grid, accountant, executor, metrics).maxSensingRadius());
    }

    /** An executor is never built over a grid whose smallest leaf already violates the bound. */
    @Test
    void anExecutorCannotBeBuiltOverAGridThatViolatesTheBound() {
        float baseClearance = Clearance.ofEdge(512f);   // 295.6
        var equal = assertThrows(IllegalArgumentException.class,
                                 () -> new TopologyExecutor(grid, accountant, metrics, baseClearance));
        assertTrue(equal.getMessage().contains(Float.toString(baseClearance)), equal.getMessage());
        var over = assertThrows(IllegalArgumentException.class,
                                () -> new TopologyExecutor(grid, accountant, metrics, 400f));
        assertTrue(over.getMessage().contains("400.0"), over.getMessage());
        assertTrue(over.getMessage().contains(Float.toString(baseClearance)), over.getMessage());
        assertEquals(Math.nextDown(baseClearance),
                     new TopologyExecutor(grid, accountant, metrics, Math.nextDown(baseClearance)).maxSensingRadius());
    }

    /** A refusal is returned as it is: no rollback, nothing unrestored, the failure event still reaches listeners. */
    @Test
    void aRefusalIsReturnedWithoutARollbackAndFiresAFailureEvent() {
        executor = executorWith(200f);
        var events = new ArrayList<com.hellblazer.luciferase.simulation.topology.events.TopologyEvent>();
        executor.addListener(events::add);

        var result = executor.execute(splitProposal(source));

        assertFalse(result.success());
        assertTrue(result.unrestoredEntities().isEmpty());
        assertEquals(ENTITIES, result.entitiesBefore());
        assertEquals(ENTITIES, result.entitiesAfter());
        assertEquals(1, events.size());
        var event = assertInstanceOf(com.hellblazer.luciferase.simulation.topology.events.SplitEvent.class, events.get(0));
        assertFalse(event.success());
    }

    // ---- helpers ----

    private TopologyExecutor executorWith(float maxSensingRadius) {
        return new TopologyExecutor(grid, accountant, metrics, maxSensingRadius);
    }

    /** Bubble id to its key's string, for every bubble in the grid. */
    private Map<UUID, String> layout() {
        var map = new HashMap<UUID, String>();
        for (var entry : grid.getBubblesWithKeys().entrySet()) {
            map.put(entry.getValue().id(), entry.getKey().toString());
        }
        return map;
    }

    private static Set<EnhancedBubble.EntityRecord> records(EnhancedBubble bubble) {
        return new HashSet<>(bubble.getAllEntityRecords());
    }

    private int totalEntities() {
        int sum = 0;
        for (var bubble : grid.getAllBubbles()) {
            sum += bubble.entityCount();
        }
        return sum;
    }

    private void populate(EnhancedBubble bubble, int count) {
        var cell = Tet.tetrahedron(grid.getKeyForBubble(bubble.id()));
        for (int i = 0; i < count; i++) {
            var uuid = new UUID(rnd.nextLong(), rnd.nextLong());
            var type = i % 2 == 0 ? EntityType.PREY : EntityType.PREDATOR;
            bubble.putRecord(new EnhancedBubble.EntityRecord(uuid.toString(), interiorPoint(cell), type, 3L,
                                                             new Vector3f(rnd.nextFloat() * 18f - 9f,
                                                                          rnd.nextFloat() * 18f - 9f,
                                                                          rnd.nextFloat() * 18f - 9f),
                                                             type, type == EntityType.PREY ? 42f : 45f));
            accountant.register(bubble.id(), uuid);
        }
    }

    /** A seeded point strictly inside the tetrahedron. */
    private Point3f interiorPoint(Tet cell) {
        var v = cell.coordinates();
        var w = new double[4];
        double sum = 0;
        for (int k = 0; k < 4; k++) {
            w[k] = 0.05 + rnd.nextDouble();
            sum += w[k];
        }
        double x = 0, y = 0, z = 0;
        for (int k = 0; k < 4; k++) {
            x += w[k] / sum * v[k].x;
            y += w[k] / sum * v[k].y;
            z += w[k] / sum * v[k].z;
        }
        return new Point3f((float) x, (float) y, (float) z);
    }

    private SplitProposal splitProposal(EnhancedBubble bubble) {
        return new SplitProposal(UUID.randomUUID(), bubble.id(), new SplitPlane(new Point3f(1f, 0f, 0f), 0f),
                                 DigestAlgorithm.DEFAULT.getOrigin(), 1_000L);
    }
}
