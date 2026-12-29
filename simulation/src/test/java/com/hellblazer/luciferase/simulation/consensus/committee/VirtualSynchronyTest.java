/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase Simulation Framework.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program.  If not, see
 * <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.simulation.consensus.committee;

import com.hellblazer.luciferase.common.time.TestClock;

import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.luciferase.simulation.causality.FirefliesViewMonitor;
import com.hellblazer.luciferase.simulation.delos.MembershipView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

/**
 * Tests for Virtual Synchrony guarantees provided by Fireflies.
 * <p>
 * Virtual Synchrony Properties:
 * 1. All nodes receive view changes in the same order
 * 2. Proposal→ViewChange ordering is consistent across all nodes
 * 3. Pending consensus is atomically aborted on view change (no orphaned proposals)
 * <p>
 * These properties prevent split-brain scenarios and ensure that committee consensus
 * operates on a consistent view of cluster membership.
 * <p>
 * Phase 7G Day 3: ViewCommitteeConsensus & OptimisticMigrator Integration
 *
 * @author hal.hildebrand
 */
public class VirtualSynchronyTest {
    // Fixed-base clock for proposal/vote timestamps (determinism mandate, Luciferase-ze0eq).
    private static final TestClock ZE0EQ_CLOCK = new TestClock(1_000L);

    private DynamicContext<Member> context;
    private ViewCommitteeSelector selector;
    private CommitteeVotingProtocol votingProtocol;
    private ViewCommitteeConsensus consensus;
    private MockViewMonitor mockMonitor;
    private Digest view1;
    private Digest view2;
    private Digest view3;
    private List<Member> members;

    @BeforeEach
    public void setUp() {
        // Create mock context with 5 members (t=1, quorum=2)
        context = Mockito.mock(DynamicContext.class);
        when(context.size()).thenReturn(5);
        when(context.toleranceLevel()).thenReturn(1);

        // Create members
        members = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            members.add(new MockMember(DigestAlgorithm.DEFAULT.getOrigin().prefix(i)));
        }

        // Create view IDs
        view1 = DigestAlgorithm.DEFAULT.digest("view1".getBytes());
        view2 = DigestAlgorithm.DEFAULT.digest("view2".getBytes());
        view3 = DigestAlgorithm.DEFAULT.digest("view3".getBytes());

        // Mock bftSubset to return first 3 members as committee (quorum = t+1 = 2)
        var committee = new java.util.LinkedHashSet<>(members.subList(0, 3));
        when(context.bftSubset(Mockito.any(Digest.class))).thenReturn((java.util.SequencedSet) committee);

        // Create mock view monitor
        mockMonitor = new MockViewMonitor(view1);

        // Create committee selector
        selector = new ViewCommitteeSelector(context);

        // Create voting protocol
        var config = CommitteeConfig.defaultConfig();
        var scheduler = Executors.newScheduledThreadPool(1);
        votingProtocol = new CommitteeVotingProtocol(context, config, scheduler);

        // Create consensus orchestrator
        consensus = new ViewCommitteeConsensus();
        consensus.setViewMonitor(mockMonitor);
        consensus.setCommitteeSelector(selector);
        consensus.setVotingProtocol(votingProtocol);
    }

    @Test
    public void testAllNodesReceiveSameViewChangeSequence() throws Exception {
        // Virtual synchrony: when a view change is delivered, EVERY node's consensus
        // instance must abort its pending proposal identically (atomic, same outcome).
        // Wire three independent ViewCommitteeConsensus instances over the same view
        // sequence, give each a pending proposal in view1, then deliver view2 to all.
        int nodeCount = 3;
        var consensusNodes = new ArrayList<ViewCommitteeConsensus>();
        var monitors = new ArrayList<MockViewMonitor>();
        var futures = new ArrayList<CompletableFuture<Boolean>>();

        for (int i = 0; i < nodeCount; i++) {
            var monitor = new MockViewMonitor(view1);
            var sel = new ViewCommitteeSelector(context);
            var vp = new CommitteeVotingProtocol(context, CommitteeConfig.defaultConfig(),
                                                 Executors.newScheduledThreadPool(1));
            var node = new ViewCommitteeConsensus();
            node.setViewMonitor(monitor);
            node.setCommitteeSelector(sel);
            node.setVotingProtocol(vp);

            var proposal = new MigrationProposal(UUID.randomUUID(), UUID.randomUUID(),
                                                 members.get(0).getId(), members.get(1).getId(),
                                                 view1, 1000L + i);
            futures.add(node.requestConsensus(proposal));
            // Partial vote (1 of quorum=2) so the proposal cannot reach quorum on its own
            // and remains in-flight until the view change aborts it.
            var committee = new ArrayList<>(sel.selectCommittee(view1));
            vp.recordVote(new Vote(proposal.proposalId(), committee.get(0).getId(), true, view1));
            consensusNodes.add(node);
            monitors.add(monitor);
        }

        // Deliver the SAME view change (view1 -> view2) to every node — the atomic step.
        for (int i = 0; i < nodeCount; i++) {
            monitors.get(i).setCurrentViewId(view2);
            consensusNodes.get(i).onViewChange(view2);
        }

        // ASSERT every node observed identical behaviour: proposal aborted (false),
        // no orphaned pending consensus. This is real system state, not fabricated lists.
        for (int i = 0; i < nodeCount; i++) {
            assertFalse(futures.get(i).get(1, TimeUnit.SECONDS),
                        "Node " + i + " must abort its proposal on the view change (return false)");
            assertFalse(consensusNodes.get(i).hasPendingProposals(),
                        "Node " + i + " must have no orphaned pending proposals after rollback");
            assertEquals(view2, monitors.get(i).getCurrentViewId(),
                         "Node " + i + " must observe view2 after the change");
        }
    }

    @Test
    public void testProposalAndViewChangeOrdering() throws Exception {
        // Test that proposal→view change ordering is consistent
        var proposal = new MigrationProposal(
            UUID.randomUUID(),
            UUID.randomUUID(),
            members.get(0).getId(),
            members.get(1).getId(),
            view1,
            ZE0EQ_CLOCK.currentTimeMillis()
        );

        // Submit proposal in view1
        var future = consensus.requestConsensus(proposal);

        // Some votes arrive in view1
        var committee = selector.selectCommittee(view1);
        var committeeList = new ArrayList<>(committee);
        votingProtocol.recordVote(new Vote(proposal.proposalId(), committeeList.get(0).getId(), true, view1));

        // View changes to view2 (before quorum reached)
        mockMonitor.setCurrentViewId(view2);
        consensus.onViewChange(view2);

        // More votes arrive (but from old view1)
        votingProtocol.recordVote(new Vote(proposal.proposalId(), committeeList.get(1).getId(), true, view1));
        votingProtocol.recordVote(new Vote(proposal.proposalId(), committeeList.get(2).getId(), true, view1));

        // Per design: View change returns false (not exception) to enable retry in new view
        // ViewCommitteeConsensus.exceptionally() catches IllegalStateException and returns false
        var result = future.get(1, TimeUnit.SECONDS);
        assertFalse(result, "View change should abort proposal and return false for retry");

        // ASSERT: Ordering guarantees that once view2 is active, no view1 proposals can execute
        assertEquals(view2, mockMonitor.getCurrentViewId());
        assertFalse(consensus.canExecuteMigration(proposal, proposal.entityId()));
    }

    @Test
    public void testRollbackGuaranteesNoOrphanedConsensus() throws Exception {
        // Test that view change causes automatic rollback of ALL pending proposals
        var proposal1 = new MigrationProposal(
            UUID.randomUUID(),
            UUID.randomUUID(),
            members.get(0).getId(),
            members.get(1).getId(),
            view1,
            ZE0EQ_CLOCK.currentTimeMillis()
        );

        var proposal2 = new MigrationProposal(
            UUID.randomUUID(),
            UUID.randomUUID(),
            members.get(0).getId(),
            members.get(2).getId(),
            view1,
            ZE0EQ_CLOCK.currentTimeMillis()
        );

        // Submit two proposals in view1
        var future1 = consensus.requestConsensus(proposal1);
        var future2 = consensus.requestConsensus(proposal2);

        // Partial votes for both
        var committee = selector.selectCommittee(view1);
        var committeeList = new ArrayList<>(committee);
        votingProtocol.recordVote(new Vote(proposal1.proposalId(), committeeList.get(0).getId(), true, view1));
        votingProtocol.recordVote(new Vote(proposal2.proposalId(), committeeList.get(0).getId(), true, view1));

        // View changes
        mockMonitor.setCurrentViewId(view2);
        consensus.onViewChange(view2);

        // BOTH proposals should be aborted (atomic rollback)
        // Per design: View change returns false (not exception) to enable retry in new view
        var result1 = future1.get(1, TimeUnit.SECONDS);
        assertFalse(result1, "Proposal1 should be aborted and return false");

        var result2 = future2.get(1, TimeUnit.SECONDS);
        assertFalse(result2, "Proposal2 should be aborted and return false");

        // ASSERT: No orphaned proposals - all pending consensus rolled back
        assertFalse(consensus.hasPendingProposals(), "All proposals should be rolled back");
    }

    // Mock Member implementation
    private static class MockMember implements Member {
        private final Digest id;

        MockMember(Digest id) {
            this.id = id;
        }

        @Override
        public Digest getId() {
            return id;
        }

        @Override
        public int compareTo(Member o) {
            return id.compareTo(o.getId());
        }

        @Override
        public boolean verify(com.hellblazer.delos.cryptography.SigningThreshold threshold, JohnHancock signature, java.io.InputStream is) {
            // Mock implementation - always valid for testing
            return true;
        }

        @Override
        public boolean verify(JohnHancock signature, java.io.InputStream is) {
            // Mock implementation - always valid for testing
            return true;
        }
    }

    // Mock ViewMonitor for testing
    private static class MockViewMonitor extends FirefliesViewMonitor {
        private Digest currentViewId;

        MockViewMonitor(Digest initialViewId) {
            super(new MockMembershipView());
            this.currentViewId = initialViewId;
            this.installed = new com.hellblazer.luciferase.simulation.delos.MembershipView.InstalledView<>(initialViewId, java.util.Set.of());
        }

        @Override
        public Digest getCurrentViewId() {
            return currentViewId;
        }

        void setCurrentViewId(Digest viewId) {
            this.currentViewId = viewId;
            this.installed = new com.hellblazer.luciferase.simulation.delos.MembershipView.InstalledView<>(viewId, java.util.Set.of());
        }

        // a new object each time the view is set, as an announcement makes one
        private volatile com.hellblazer.luciferase.simulation.delos.MembershipView.InstalledView<Object> installed;

        @Override
        public com.hellblazer.luciferase.simulation.delos.MembershipView.InstalledView<?> installedView() {
            return installed;
        }
    }

    // Mock MembershipView
    private static class MockMembershipView implements MembershipView<Member> {
        @Override
        public InstalledView<Member> installedView() {
            return null;  // this double announces no view
        }

        @Override
        public boolean identifiesViews() {
            return false;
        }

        @Override
        public void addListener(java.util.function.Consumer<ViewChange<Member>> listener) {}

        @Override
        public Stream<Member> getMembers() {
            return Stream.empty();
        }

        @Override
        public Stream<Member> activeMembers() {
            return Stream.empty();
        }
    }
}
