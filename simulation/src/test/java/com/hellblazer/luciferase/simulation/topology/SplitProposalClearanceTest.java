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

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.TetreeBubbleGrid;
import com.hellblazer.luciferase.simulation.consensus.committee.ViewCommitteeConsensus;
import com.hellblazer.luciferase.simulation.consensus.ownership.BubbleOwnershipResolver;
import com.hellblazer.luciferase.simulation.distributed.integration.EntityAccountant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.Mockito;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Luciferase-c06zz: a split whose children would have a clearance at or below R_max is rejected by validation, before the vote,
 * and the consensus path does it when the coordinator knows R_max. The grid is one cube of 512: base leaves at level 12 (clearance
 * 295.6), their children at level 13 (edge 256, clearance 147.8). The source bubble holds 5,001 entities, one over the split threshold.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)  // a hang guard, not a performance bound
class SplitProposalClearanceTest {

    private static final float CHILD_CLEARANCE = Clearance.ofEdge(256f);

    private TetreeBubbleGrid grid;
    private EntityAccountant accountant;
    private EnhancedBubble source;
    private TopologyConsensusCoordinator coordinator;
    private ViewCommitteeConsensus consensus;

    @BeforeEach
    void setUp() {
        grid = new TetreeBubbleGrid((byte) 21);
        grid.createOneCubeBubbles(512f, 10L);
        accountant = new EntityAccountant();
        source = grid.getBubblesWithKeys().values().iterator().next();
        for (int i = 0; i < 5001; i++) {
            var id = new UUID(0xC06FFL, i);
            source.addEntity(id.toString(), new Point3f(i * 0.01f, i * 0.01f, i * 0.01f), null);
            accountant.register(source.id(), id);
        }
        coordinator = new TopologyConsensusCoordinator(grid, 10_000L);
        coordinator.setClock(new TestClock(1_000L));
        consensus = Mockito.mock(ViewCommitteeConsensus.class);
        coordinator.setConsensusProtocol(consensus);
        var local = DigestAlgorithm.DEFAULT.digest("c06zz-local-member");
        coordinator.setOwnershipResolver(fixedOwner(local));
        when(consensus.requestConsensus(any())).thenReturn(CompletableFuture.completedFuture(true));
    }

    @AfterEach
    void tearDown() {
        for (var bubble : new ArrayList<>(grid.getAllBubbles())) {
            bubble.close();
        }
    }

    /** R_max equal to the children's clearance is rejected, a float below it is accepted, and zero refuses nothing. */
    @Test
    void validationRejectsASplitWhoseChildrenDoNotClearRMax() {
        var proposal = proposal();

        var equal = proposal.validate(grid, CHILD_CLEARANCE);
        assertFalse(equal.isValid(), "the bound is strict: equal is rejected");
        assertTrue(equal.reason().contains(Float.toString(CHILD_CLEARANCE)), equal.reason());
        assertTrue(equal.reason().contains("R_max"), equal.reason());

        assertTrue(proposal.validate(grid, Math.nextDown(CHILD_CLEARANCE)).isValid(), "just below passes");
        assertTrue(proposal.validate(grid, 0f).isValid(), "no radius refuses nothing");
        assertTrue(proposal.validate(grid).isValid(), "the one-argument form does not see R_max");
        assertFalse(proposal.validate(grid, 200f).isValid());
    }

    /** The other checks still come first: a bubble that is not over the threshold is rejected for that, whatever R_max. */
    @Test
    void theOrdinaryChecksStillApply() {
        var quiet = grid.getBubblesWithKeys().values().stream().filter(b -> b != source).findFirst().orElseThrow();
        var result = proposal(quiet.id()).validate(grid, 0f);
        assertFalse(result.isValid());
        assertTrue(result.reason().contains("split threshold"), result.reason());
    }

    /** A doomed split is not voted on, and its cooldown reservation is given back. */
    @Test
    void consensusRejectsASplitTheClearanceCheckWouldRefuse() {
        coordinator.setMaxSensingRadius(200f);   // below the base leaves' 295.6, above the children's 147.8

        var approved = coordinator.requestConsensus(proposal()).join();

        assertFalse(approved);
        verify(consensus, never()).requestConsensus(any());
        assertTrue(coordinator.canProposeTopologyChange(proposal()), "the rejected proposal left no cooldown");
    }

    /** The coordinator agrees with the executor: the split it rejects is the split the executor refuses. */
    @Test
    void theCoordinatorAndTheExecutorAgree() {
        var metrics = new TopologyMetrics();
        var executor = new TopologyExecutor(grid, accountant, metrics, 200f);
        coordinator.setMaxSensingRadius(200f);
        assertFalse(coordinator.requestConsensus(proposal()).join());
        assertFalse(executor.execute(proposal()).success());
        assertEquals(1L, metrics.splitsRefusedByClearance());
    }

    /** With R_max below the children's clearance the vote runs, as it does with no radius set. */
    @Test
    void consensusApprovesASplitThatClears() {
        coordinator.setMaxSensingRadius(100f);

        assertTrue(coordinator.requestConsensus(proposal()).join());
        verify(consensus, times(1)).requestConsensus(any());
    }

    @Test
    void withoutARadiusTheCoordinatorRefusesNothing() {
        assertTrue(coordinator.requestConsensus(proposal()).join());
        verify(consensus, times(1)).requestConsensus(any());
    }

    @Test
    void theRadiusMustBeZeroOrPositive() {
        assertThrows(IllegalArgumentException.class, () -> coordinator.setMaxSensingRadius(-1f));
        assertThrows(IllegalArgumentException.class, () -> coordinator.setMaxSensingRadius(Float.NaN));
    }

    /**
     * A source bubble at the finest level (21) has no children to check: validation with a radius does not throw (the children's
     * level, 22, has no clearance) and leaves the decision to the ordinary checks, which here pass; the splitter then fails the
     * split for its own reason (cannot refine at max level).
     */
    @Test
    void aSourceAtTheFinestLevelIsLeftToTheOrdinaryChecks() {
        var fine = new TetreeBubbleGrid((byte) 21);
        try {
            var bubble = new EnhancedBubble(UUID.randomUUID(), (byte) 21, 10L);
            fine.addBubble(bubble, com.hellblazer.luciferase.lucien.tetree.TetreeKey.create((byte) 21, 0L, 0L));
            assertEquals(21, fine.getKeyForBubble(bubble.id()).getLevel());
            for (int i = 0; i < 5001; i++) {
                bubble.addEntity(new UUID(0xC06FFL, i).toString(), new Point3f(i * 0.01f, i * 0.01f, i * 0.01f), null);
            }
            var splitProposal = new SplitProposal(UUID.randomUUID(), bubble.id(), new SplitPlane(new Point3f(1f, 0f, 0f), 25f),
                                                  DigestAlgorithm.DEFAULT.getOrigin(), 1_000L);
            assertTrue(splitProposal.validate(fine).isValid(), "the ordinary checks pass");

            var result = splitProposal.validate(fine, 200f);

            assertTrue(result.isValid(), "no clearance check at the finest level: " + result.reason());
        } finally {
            for (var bubble : new ArrayList<>(fine.getAllBubbles())) {
                bubble.close();
            }
        }
    }

    private SplitProposal proposal() {
        return proposal(source.id());
    }

    private SplitProposal proposal(UUID bubbleId) {
        var bubble = grid.getBubbleById(bubbleId);
        float minX = Float.POSITIVE_INFINITY;
        float maxX = Float.NEGATIVE_INFINITY;
        for (var record : bubble.getAllEntityRecords()) {
            minX = Math.min(minX, record.position().x);
            maxX = Math.max(maxX, record.position().x);
        }
        if (minX > maxX) {
            minX = maxX = 0f;
        }
        return new SplitProposal(UUID.randomUUID(), bubbleId, new SplitPlane(new Point3f(1f, 0f, 0f), (minX + maxX) / 2f),
                                 DigestAlgorithm.DEFAULT.getOrigin(), 1_000L);
    }

    private static BubbleOwnershipResolver fixedOwner(Digest owner) {
        return new BubbleOwnershipResolver() {
            @Override
            public Digest resolveOwningMember(UUID bubbleId) {
                return owner;
            }

            @Override
            public Digest localMember() {
                return owner;
            }

            @Override
            public Digest memberDigestForNode(UUID nodeId) {
                return owner;
            }

            @Override
            public boolean isActiveMember(Digest member) {
                return true;
            }
        };
    }
}
