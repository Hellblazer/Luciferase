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
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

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

    // ---- Luciferase-vn2qx: a proposal that passes validate(), and the cases the 400-entity test does not reach ----

    /** More entities than {@link SplitProposal#validate} accepts as a split. */
    private static final int VALID_ENTITIES = 5_100;

    /**
     * The proposal the consensus coordinator would have put to the vote: it passes {@code validate} (more than 5000
     * entities, the plane meets the entity bounds). The executor runs it, every entity ends in exactly one child that
     * contains it, the children's entity sets are disjoint and together are the source's, and the stores agree with
     * the accountant. The plane is not used by the splitter; it only has to be there.
     */
    @Test
    void execute_proposalThatPassesValidate_splitsAndTheChildrenAreDisjoint() {
        var seedTet = centreCell();
        var source = grid.getBubble(seedTet.tmIndex());
        populate(source, seedTet, new Random(0xC0FFEEL), VALID_ENTITIES);
        var proposal = proposalThroughTheCell(source, seedTet);
        var validation = proposal.validate(grid);
        assertTrue(validation.isValid(), "the proposal must pass validate(): " + validation.reason());

        var result = executor.execute(proposal);

        assertTrue(result.success(), result.message());
        assertEquals(VALID_ENTITIES, result.entitiesAfter());
        assertNull(grid.getBubbleById(source.id()));
        var seen = new java.util.HashSet<String>();
        for (var child : seedTet.geometricSubdivide()) {
            var childBubble = grid.getBubble(child.tmIndex());
            assertNotNull(childBubble);
            for (var record : childBubble.getAllEntityRecords()) {
                assertTrue(seen.add(record.id()), "entity " + record.id() + " is in more than one child");
                assertTrue(child.contains12DOP(record.position().x, record.position().y, record.position().z));
                assertEquals(childBubble.id(), accountant.getLocationOfEntity(UUID.fromString(record.id())));
            }
            assertEquals(childBubble.entityCount(), accountant.entitiesInBubble(childBubble.id()).size(),
                         "the accountant holds what the child holds");
        }
        assertEquals(VALID_ENTITIES, seen.size(), "the children's sets together are the source's");
        assertTrue(accountant.validate().success());
    }

    /**
     * A cell on the world boundary (the one that contains a corner of the world): its entities include points on the
     * faces between its children, which two or more children contain. Each lands in exactly one child, none is lost.
     */
    @Test
    void execute_boundaryCellWithEntitiesOnChildFaces_putsEveryEntityInOneChild() {
        var seedTet = grid.getSpatialIndex().locateTetrahedron(new Point3f(0.5f, 0.5f, 0.5f), grid.getBaseLevel());
        assertNotNull(seedTet);
        var source = grid.getBubble(seedTet.tmIndex());
        assertNotNull(source, "the corner cell must be a registered bubble");
        populate(source, seedTet, new Random(0xB0DL), 200);
        // Midpoints of the parent's six edges are vertices of the Bey children: every child that has one contains it.
        var v = seedTet.coordinates();
        int onFaces = 0;
        for (int a = 0; a < 4; a++) {
            for (int b = a + 1; b < 4; b++) {
                var id = UUID.randomUUID();
                source.addEntity(id.toString(),
                                 new Point3f((v[a].x + v[b].x) / 2f, (v[a].y + v[b].y) / 2f, (v[a].z + v[b].z) / 2f), null);
                accountant.register(source.id(), id);
                onFaces++;
            }
        }
        assertEquals(6, onFaces);
        int total = totalEntities();
        assertEquals(206, total);

        var result = executor.execute(splitProposal(source));

        assertTrue(result.success(), result.message());
        assertEquals(total, totalEntities());
        var seen = new java.util.HashSet<String>();
        for (var child : seedTet.geometricSubdivide()) {
            for (var record : grid.getBubble(child.tmIndex()).getAllEntityRecords()) {
                assertTrue(seen.add(record.id()), "entity " + record.id() + " is in more than one child");
            }
        }
        assertEquals(total, seen.size());
        assertTrue(accountant.validate().success());
    }

    /** A child of a split is a leaf like any other: splitting it again replaces it by its own 8 children. */
    @Test
    void execute_splitOfAChildOfASplit_replacesItByItsOwnChildren() {
        var seedTet = centreCell();
        var source = grid.getBubble(seedTet.tmIndex());
        populate(source, seedTet, new Random(0x2B1L), ENTITIES);
        assertTrue(executor.execute(splitProposal(source)).success());
        int bubbles = grid.getBubbleCount();

        // The fullest child is split again.
        var child = seedTet.geometricSubdivide()[0];
        for (var c : seedTet.geometricSubdivide()) {
            if (grid.getBubble(c.tmIndex()).entityCount() > grid.getBubble(child.tmIndex()).entityCount()) {
                child = c;
            }
        }
        var childBubble = grid.getBubble(child.tmIndex());
        int inChild = childBubble.entityCount();
        assertTrue(inChild > 0, "the child to split holds entities");

        var result = executor.execute(splitProposal(childBubble));

        assertTrue(result.success(), result.message());
        assertEquals(bubbles + 7, grid.getBubbleCount());
        assertNull(grid.getBubbleById(childBubble.id()));
        int inGrandchildren = 0;
        for (var grandchild : child.geometricSubdivide()) {
            var gb = grid.getBubble(grandchild.tmIndex());
            assertNotNull(gb, "every grandchild is registered");
            for (var record : gb.getAllEntityRecords()) {
                var p = record.position();
                assertTrue(grandchild.contains12DOP(p.x, p.y, p.z));
            }
            inGrandchildren += gb.entityCount();
        }
        assertEquals(inChild, inGrandchildren);
        assertEquals(ENTITIES, totalEntities());
        assertTrue(accountant.validate().success());
        assertEquals(2L, metrics.getSplitMetrics().successfulSplits());
    }

    /**
     * The rollback path on a partition grid: the validation after the split fails, the executor rolls back, and the grid
     * and the stores are as they were (the source back, the children gone, every entity in the source again).
     */
    @Test
    void execute_whenValidationFailsAfterTheSplit_rollsBackOnAPartitionGrid() {
        var seedTet = centreCell();
        var source = grid.getBubble(seedTet.tmIndex());
        populate(source, seedTet, new Random(0x70L), ENTITIES);
        int bubbles = grid.getBubbleCount();
        var failing = new EntityAccountant() {
            private boolean failed;

            @Override
            public com.hellblazer.luciferase.simulation.distributed.integration.EntityValidationResult validate() {
                if (!failed && grid.getBubbleCount() > bubbles) {
                    failed = true;
                    return new com.hellblazer.luciferase.simulation.distributed.integration.EntityValidationResult(
                        false, 1, List.of("injected"));
                }
                return super.validate();
            }
        };
        for (var id : accountant.entitiesInBubble(source.id())) {
            failing.register(source.id(), id);
        }
        var rollbackExecutor = new TopologyExecutor(grid, failing, new TopologyMetrics());

        var result = rollbackExecutor.execute(splitProposal(source));

        assertFalse(result.success());
        assertEquals(bubbles, grid.getBubbleCount(), "the children are gone");
        assertSame(source, grid.getBubbleById(source.id()), "the source is back");
        assertEquals(ENTITIES, source.entityCount(), "every record is back in the source");
        assertEquals(ENTITIES, failing.entitiesInBubble(source.id()).size());
        assertTrue(result.unrestoredEntities().isEmpty());
        assertTrue(failing.validate().success());
    }

    private Tet centreCell() {
        float cc = WORLD.center();
        var seedTet = grid.getSpatialIndex().locateTetrahedron(new Point3f(cc, cc, cc), grid.getBaseLevel());
        assertNotNull(seedTet);
        assertNotNull(grid.getBubble(seedTet.tmIndex()), "the world-centre cell must be a registered bubble");
        return seedTet;
    }

    private SplitProposal splitProposal(com.hellblazer.luciferase.simulation.bubble.EnhancedBubble bubble) {
        return new SplitProposal(UUID.randomUUID(), bubble.id(), new SplitPlane(new Point3f(1f, 0f, 0f), 0f),
                                 DigestAlgorithm.DEFAULT.getOrigin(), CLOCK.currentTimeMillis());
    }

    /** A plane through the middle of the cell's entities (normal x, offset at the entities' mean x). */
    private SplitProposal proposalThroughTheCell(com.hellblazer.luciferase.simulation.bubble.EnhancedBubble bubble, Tet cell) {
        var v = cell.coordinates();
        float meanX = (v[0].x + v[1].x + v[2].x + v[3].x) / 4f;
        return new SplitProposal(UUID.randomUUID(), bubble.id(), new SplitPlane(new Point3f(1f, 0f, 0f), meanX),
                                 DigestAlgorithm.DEFAULT.getOrigin(), CLOCK.currentTimeMillis());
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

    /**
     * A split on a legacy (non-partition) grid is refused by the splitter, which the class doc promises
     * (NOT_PARTITION_GRID). The executor treats it as a refusal: no rollback runs (nothing was changed), the entities
     * are as they were, the result says why, and a failed SplitEvent is fired.
     */
    @Test
    void execute_splitOnALegacyGrid_isRefusedWithoutARollback() {
        var legacy = new TetreeBubbleGrid((byte) 21);
        legacy.createBubbles(1, (byte) 1, 10L);
        assertEquals(-1, legacy.getBaseLevel());
        var legacyAccountant = new EntityAccountant();
        var legacyMetrics = new TopologyMetrics();
        var legacyExecutor = new TopologyExecutor(legacy, legacyAccountant, legacyMetrics);
        var bubble = legacy.getAllBubbles().iterator().next();
        for (int i = 0; i < 5; i++) {
            var id = UUID.randomUUID();
            bubble.putRecord(new com.hellblazer.luciferase.simulation.bubble.EnhancedBubble.EntityRecord(
                id.toString(), new Point3f(1f + i, 1f, 1f), "e" + i, 1L));
            legacyAccountant.register(bubble.id(), id);
        }
        var events = new ArrayList<TopologyEvent>();
        legacyExecutor.addListener(events::add);
        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(TopologyExecutor.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            var result = legacyExecutor.execute(splitProposal(bubble));

            assertFalse(result.success());
            assertTrue(result.message().contains("partition grid"), result.message());
            assertEquals(5, result.entitiesBefore());
            assertEquals(5, result.entitiesAfter());
            assertTrue(result.unrestoredEntities().isEmpty());
            assertEquals(1, legacy.getBubbleCount(), "no child was created");
            assertEquals(5, bubble.entityCount());
            assertEquals(1, events.size());
            assertTrue(events.get(0) instanceof SplitEvent split && !split.success(), "one failed SplitEvent");
            assertTrue(appender.list.stream().noneMatch(e -> e.getFormattedMessage().contains("ROLLBACK")),
                       "a refusal runs no rollback");
            assertEquals(1L, legacyMetrics.getSplitMetrics().failuresByReason().get("NOT_PARTITION_GRID"));
        } finally {
            logger.detachAppender(appender);
        }
    }

    /**
     * A failed and rolled-back operation is logged as a failure, not as "Topology change successful" (the fenced
     * two-bubble merge fails without changing anything; the rollback is a no-op).
     */
    @Test
    void execute_failedMerge_isLoggedAsFailedAndRolledBackNotAsSuccessful() {
        var bubble1 = grid.getAllBubbles().iterator().next();
        var bubble2Id = grid.getNeighbors(bubble1.id()).iterator().next();
        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(TopologyExecutor.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            var result = executor.execute(new MergeProposal(UUID.randomUUID(), bubble1.id(), bubble2Id,
                                                            DigestAlgorithm.DEFAULT.getOrigin(),
                                                            CLOCK.currentTimeMillis()));

            assertFalse(result.success());
            assertTrue(appender.list.stream().anyMatch(e -> e.getLevel() == Level.WARN
                                                            && e.getFormattedMessage().startsWith(
                                                                "Topology change failed and rolled back: ")
                                                            && e.getFormattedMessage().contains("entities retained")),
                       "the failure is logged at warn");
            assertTrue(appender.list.stream().noneMatch(e -> e.getFormattedMessage().contains("Topology change successful")),
                       "and never as a success");
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    void execute_nullProposal_throws() {
        assertThrows(NullPointerException.class, () -> executor.execute(null));
    }

    /** Seeded random points strictly inside {@code cell} (barycentric weights kept off the faces). */
    private void populate(com.hellblazer.luciferase.simulation.bubble.EnhancedBubble bubble, Tet cell, Random rnd) {
        populate(bubble, cell, rnd, ENTITIES);
    }

    private void populate(com.hellblazer.luciferase.simulation.bubble.EnhancedBubble bubble, Tet cell, Random rnd,
                          int count) {
        var v = cell.coordinates();
        for (int i = 0; i < count; i++) {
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
