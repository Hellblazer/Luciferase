/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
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
import com.hellblazer.luciferase.simulation.bubble.TetreeBubbleGrid;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import com.hellblazer.luciferase.simulation.distributed.integration.EntityAccountant;
import com.hellblazer.luciferase.simulation.topology.events.SplitEvent;
import com.hellblazer.luciferase.simulation.topology.events.TopologyEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A split through the public {@link TopologyExecutor#execute} runs the real Bey-refinement split
 * on a partition grid (RDR-018 AC-0 lifted, Luciferase-0lwv8), and an arbitrary two-bubble
 * {@link MergeProposal} stays rejected (RDR-018 AC-4, permanent).
 * <p>
 * The split test populates one base-level cell with seeded random interior points and checks, per
 * entity, that the child bubble it ended in contains it by {@code contains12DOP}, that the entity
 * total is conserved, that the 8 children replace the source, and that the accountant validates.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class TopologyExecutorSplitTest {

    private static final TestClock   CLOCK = new TestClock(1_000L);
    private static final WorldBounds WORLD = new WorldBounds(0.0f, 100.0f);
    private static final int         ENTITIES = 400;

    private TetreeBubbleGrid grid;
    private EntityAccountant accountant;
    private TopologyMetrics  metrics;
    private TopologyExecutor executor;

    @BeforeEach
    void setUp() {
        grid       = new TetreeBubbleGrid((byte) 21);
        grid.createBubbles(8, WORLD, 10L);
        accountant = new EntityAccountant();
        metrics    = new TopologyMetrics();
        executor   = new TopologyExecutor(grid, accountant, metrics);
    }

    @Test
    void execute_splitProposal_runsBeySplitOnPartitionGrid() {
        assertTrue(grid.getBaseLevel() > 0, "grid must be a single-level partition");

        // The cell containing the world centre is the source leaf.
        float cc = WORLD.center();
        var seedTet = grid.getSpatialIndex().locateTetrahedron(new Point3f(cc, cc, cc), grid.getBaseLevel());
        assertNotNull(seedTet);
        var source = grid.getBubble(seedTet.tmIndex());
        assertNotNull(source, "the world-centre cell must be a registered bubble");

        populate(source, seedTet, new Random(0x1B8L));
        int bubblesBefore = grid.getBubbleCount();
        int totalBefore = totalEntities();
        assertEquals(ENTITIES, totalBefore);

        var events = new ArrayList<TopologyEvent>();
        executor.addListener(events::add);

        var result = executor.execute(new SplitProposal(UUID.randomUUID(), source.id(),
                                                        new SplitPlane(new Point3f(1f, 0f, 0f), 0f),
                                                        DigestAlgorithm.DEFAULT.getOrigin(),
                                                        CLOCK.currentTimeMillis()));

        assertTrue(result.success(), "execute(SplitProposal) must run the split: " + result.message());
        assertFalse(result.message().contains("fence"), "no fence message: " + result.message());
        assertEquals(totalBefore, result.entitiesBefore());
        assertEquals(totalBefore, result.entitiesAfter());

        // The source leaf is replaced by its 8 Bey children: +7 bubbles.
        assertNull(grid.getBubbleById(source.id()), "source bubble must be removed");
        assertFalse(grid.containsBubble(seedTet.tmIndex()), "source key must be gone");
        assertEquals(bubblesBefore + 7, grid.getBubbleCount());

        // Conservation and per-entity containment.
        assertEquals(totalBefore, totalEntities(), "entity total must be conserved");
        var children = seedTet.geometricSubdivide();
        int contained = 0;
        for (var child : children) {
            var childBubble = grid.getBubble(child.tmIndex());
            assertNotNull(childBubble, "every Bey child must be a registered bubble");
            for (var record : childBubble.getAllEntityRecords()) {
                var p = record.position();
                assertTrue(child.contains12DOP(p.x, p.y, p.z),
                           "entity at " + p + " must be contained by its child tet " + child);
                assertTrue(accountant.entitiesInBubble(childBubble.id()).contains(UUID.fromString(record.id())),
                           "accountant must place the entity in the child bubble holding it");
                contained++;
            }
        }
        assertEquals(totalBefore, contained, "every entity must be in a child bubble");
        assertTrue(accountant.validate().success(), "accountant must validate after the split");

        // Metrics and event.
        assertEquals(1L, metrics.getSplitMetrics().successfulSplits());
        assertEquals(0L, metrics.getSplitMetrics().failedSplits());
        assertEquals(1, events.size());
        var event = assertInstanceOf(SplitEvent.class, events.get(0));
        assertTrue(event.success());
        assertEquals(source.id(), event.sourceBubbleId());
    }

    @Test
    void execute_mergeProposal_isStillRejected() {
        var bubble1 = grid.getAllBubbles().iterator().next();
        var neighbours = grid.getNeighbors(bubble1.id());
        assertFalse(neighbours.isEmpty(), "partition cell must have a neighbour");
        var bubble2Id = neighbours.iterator().next();

        int bubblesBefore = grid.getBubbleCount();
        var result = executor.execute(new MergeProposal(UUID.randomUUID(), bubble1.id(), bubble2Id,
                                                        DigestAlgorithm.DEFAULT.getOrigin(),
                                                        CLOCK.currentTimeMillis()));

        assertFalse(result.success(), "arbitrary two-bubble merge must stay rejected");
        assertTrue(result.message().contains("AC-4"), "message names AC-4: " + result.message());
        assertEquals(bubblesBefore, grid.getBubbleCount(), "a rejected merge removes no bubble");
        assertNotNull(grid.getBubbleById(bubble2Id), "bubble2 must remain");
        assertTrue(accountant.validate().success());
    }

    @Test
    void execute_nullProposal_throws() {
        assertThrows(NullPointerException.class, () -> executor.execute(null));
    }

    /** Seeded random points strictly inside {@code cell} (barycentric weights kept off the faces). */
    private void populate(com.hellblazer.luciferase.simulation.bubble.EnhancedBubble bubble, Tet cell, Random rnd) {
        var v = cell.coordinates();
        for (int i = 0; i < ENTITIES; i++) {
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
            var id = UUID.randomUUID();
            bubble.addEntity(id.toString(), new Point3f((float) x, (float) y, (float) z), null);
            accountant.register(bubble.id(), id);
        }
    }

    private int totalEntities() {
        int total = 0;
        for (var b : grid.getAllBubbles()) {
            total += accountant.entitiesInBubble(b.id()).size();
        }
        return total;
    }
}
