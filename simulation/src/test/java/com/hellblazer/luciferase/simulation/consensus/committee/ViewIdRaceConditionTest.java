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
import com.hellblazer.delos.membership.Member;
import com.hellblazer.luciferase.simulation.causality.FirefliesViewMonitor;
import com.hellblazer.luciferase.simulation.delos.MembershipView;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

/**
 * CRITICAL TEST: View ID race condition prevention.
 * <p>
 * This test validates the fix for the double-commit race condition identified by substantive-critic.
 * <p>
 * Race Condition Scenario:
 * <pre>
 * t1: Committee approves E: A→B (viewId=V1)
 * t2: View changes to V2  ← Entity could start migrating to B here
 * t3: New committee approves E: C→D (viewId=V2)
 * t4: E ends up in both B and D ← CORRUPTION!
 * </pre>
 * <p>
 * Solution: View ID verification ensures proposal.viewId() == getCurrentViewId() before execution.
 * Proposals with stale viewIds are immediately aborted.
 * <p>
 * Phase 7G Day 3: ViewCommitteeConsensus & OptimisticMigrator Integration
 *
 * @author hal.hildebrand
 */
public class ViewIdRaceConditionTest {
    // Fixed-base clock for proposal/vote timestamps (determinism mandate, Luciferase-ze0eq).
    private static final TestClock ZE0EQ_CLOCK = new TestClock(1_000L);

    private DynamicContext<Member> context;
    private ViewCommitteeSelector selector;
    private CommitteeVotingProtocol votingProtocol;
    private ViewCommitteeConsensus consensus;
    private MockViewMonitor mockMonitor;
    private ScheduledExecutorService scheduler;
    private Digest view1;
    private Digest view2;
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

        // Mock bftSubset to return first 3 members as committee (quorum = t+1 = 2)
        var committee = new java.util.LinkedHashSet<>(members.subList(0, 3));
        when(context.bftSubset(Mockito.any(Digest.class))).thenReturn((java.util.SequencedSet) committee);

        // Mock allMembers for Byzantine validation (ViewCommitteeSelector.isNodeInView)
        // Use thenAnswer to create fresh stream for each call (streams can only be consumed once)
        when(context.allMembers()).thenAnswer(invocation -> members.stream());
        when(context.active()).thenAnswer(invocation -> members.stream());
        when(context.isActive(org.mockito.Mockito.any(com.hellblazer.delos.cryptography.Digest.class))).thenReturn(true);



        // Create view IDs
        view1 = DigestAlgorithm.DEFAULT.digest("view1".getBytes());
        view2 = DigestAlgorithm.DEFAULT.digest("view2".getBytes());

        // Create mock view monitor
        mockMonitor = new MockViewMonitor(view1);

        // Create committee selector
        selector = new ViewCommitteeSelector(context);

        // Create voting protocol
        var config = CommitteeConfig.defaultConfig();
        scheduler = Executors.newScheduledThreadPool(1);
        votingProtocol = new CommitteeVotingProtocol(context, config, scheduler);

        // Create consensus orchestrator
        consensus = new ViewCommitteeConsensus();
        consensus.setViewMonitor(mockMonitor);
        consensus.setCommitteeSelector(selector);
        consensus.setVotingProtocol(votingProtocol);
    }

    @AfterEach
    public void tearDown() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    @Test
    public void testDoubleCommitPrevention() throws Exception {
        // CRITICAL: Entity cannot migrate to both targets across view boundary
        var entityId = UUID.randomUUID();
        // Use actual member IDs from members list (Byzantine validation requires nodes exist in view)
        var source = members.get(0).getId();
        var targetA = members.get(1).getId();
        var targetB = members.get(2).getId();

        // t1: Committee votes to migrate entity to targetA in view1
        var proposal1 = new MigrationProposal(
            UUID.randomUUID(),
            entityId,
            source,
            targetA,
            view1,
            ZE0EQ_CLOCK.currentTimeMillis()
        );

        var future1 = consensus.requestConsensus(proposal1);

        // Simulate quorum votes for proposal1 (quorum=2)
        // CRITICAL: Use actual committee member IDs, not arbitrary hashes
        for (int i = 0; i < 2; i++) {
            votingProtocol.recordVote(new Vote(proposal1.proposalId(), members.get(i).getId(), true, view1));
        }

        // Wait for proposal1 approval
        var result1 = future1.get(1, TimeUnit.SECONDS);
        assertTrue(result1, "Proposal1 should be approved");

        // t2: View changes to view2
        mockMonitor.setCurrentViewId(view2);
        consensus.onViewChange(view2);

        // t3: New committee tries to migrate SAME entity to targetB in view2
        var proposal2 = new MigrationProposal(
            UUID.randomUUID(),
            entityId,
            source,
            targetB,
            view2,
            ZE0EQ_CLOCK.currentTimeMillis()
        );

        var future2 = consensus.requestConsensus(proposal2);

        // New committee votes for approval (quorum=2)
        // CRITICAL: Use actual committee member IDs, not arbitrary hashes
        for (int i = 0; i < 2; i++) {
            votingProtocol.recordVote(new Vote(proposal2.proposalId(), members.get(i).getId(), true, view2));
        }

        var result2 = future2.get(1, TimeUnit.SECONDS);
        assertTrue(result2, "Proposal2 should be approved");

        // CRITICAL ASSERTION: Only proposal2 should execute (view2 is current)
        // Proposal1 execution should be blocked because viewId=view1 but current=view2
        assertFalse(consensus.canExecuteMigration(proposal1, entityId), "OLD VIEW proposal1 should be rejected");
        assertTrue(consensus.canExecuteMigration(proposal2, entityId), "CURRENT VIEW proposal2 should be accepted");
    }

    @Test
    public void testViewIdMatchingBetweenProposalAndVote() throws Exception {
        // Votes must have same viewId as proposal
        // Use actual member IDs from members list (Byzantine validation requires nodes exist in view)
        var proposal = new MigrationProposal(
            UUID.randomUUID(),
            UUID.randomUUID(),
            members.get(0).getId(),  // source
            members.get(1).getId(),  // target
            view1,
            ZE0EQ_CLOCK.currentTimeMillis()
        );

        var future = consensus.requestConsensus(proposal);

        // First vote with correct view1
        // CRITICAL: Use actual committee member IDs, not arbitrary hashes
        votingProtocol.recordVote(new Vote(proposal.proposalId(), members.get(0).getId(), true, view1));

        // Second vote with WRONG view2 (should be ignored)
        // CRITICAL: Use actual committee member IDs, not arbitrary hashes
        votingProtocol.recordVote(new Vote(proposal.proposalId(), members.get(1).getId(), true, view2));

        // recordVote evaluates quorum synchronously and ignores wrong-view votes inline, so the future's state
        // is settled the moment recordVote returns — no Thread.sleep needed (Luciferase-lch80). With only one
        // valid (view1) vote counted, quorum is not reached.
        assertFalse(future.isDone(), "wrong-view vote must not count toward quorum: future must stay pending");

        // Positive control: a SECOND valid (view1) vote reaches quorum and completes consensus, proving the
        // only thing missing was a valid vote — i.e. the view2 vote was genuinely rejected, not merely slow.
        votingProtocol.recordVote(new Vote(proposal.proposalId(), members.get(1).getId(), true, view1));
        assertTrue(future.get(2, TimeUnit.SECONDS), "two valid same-view votes must reach quorum");
    }

    @Test
    public void testRaceConditionWith5NodeCommittee() throws Exception {
        // Byzantine scenario: view changes during voting
        var entityId = UUID.randomUUID();
        // Use actual member IDs from members list (Byzantine validation requires nodes exist in view)
        var proposal = new MigrationProposal(
            UUID.randomUUID(),
            entityId,
            members.get(0).getId(),  // source
            members.get(1).getId(),  // target
            view1,
            ZE0EQ_CLOCK.currentTimeMillis()
        );

        var future = consensus.requestConsensus(proposal);

        // First vote arrives
        // CRITICAL: Use actual committee member IDs, not arbitrary hashes
        votingProtocol.recordVote(new Vote(proposal.proposalId(), members.get(0).getId(), true, view1));

        // VIEW CHANGES mid-voting
        mockMonitor.setCurrentViewId(view2);
        consensus.onViewChange(view2);

        // Second vote arrives (but view has changed)
        // CRITICAL: Use actual committee member IDs, not arbitrary hashes
        votingProtocol.recordVote(new Vote(proposal.proposalId(), members.get(1).getId(), true, view1));

        // Per design: View change returns false (not exception) to enable retry in new view
        // ViewCommitteeConsensus.exceptionally() catches IllegalStateException and returns false
        var result = future.get(1, TimeUnit.SECONDS);
        assertFalse(result, "View change should abort proposal and return false for retry");

        // Double-check: cannot execute migration from old view
        assertFalse(consensus.canExecuteMigration(proposal, entityId), "Proposal from old view should not execute");
    }

    @Test
    public void testEarlyViewChangeInterrupt() throws Exception {
        // View change before any votes arrive (simulates slow network)
        // Use actual member IDs from members list (Byzantine validation requires nodes exist in view)
        var proposal = new MigrationProposal(
            UUID.randomUUID(),
            UUID.randomUUID(),
            members.get(0).getId(),  // source
            members.get(1).getId(),  // target
            view1,
            ZE0EQ_CLOCK.currentTimeMillis()
        );

        var future = consensus.requestConsensus(proposal);

        // View changes IMMEDIATELY (before any votes)
        mockMonitor.setCurrentViewId(view2);
        consensus.onViewChange(view2);

        // Try to vote (should be ignored - proposal already aborted)
        // CRITICAL: Use actual committee member IDs, not arbitrary hashes
        for (int i = 0; i < 2; i++) {
            votingProtocol.recordVote(new Vote(proposal.proposalId(), members.get(i).getId(), true, view1));
        }

        // Per design: View change returns false (not exception) to enable retry in new view
        // ViewCommitteeConsensus.exceptionally() catches IllegalStateException and returns false
        var result = future.get(1, TimeUnit.SECONDS);
        assertFalse(result, "View change should abort proposal and return false for retry");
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
        public boolean verify(com.hellblazer.delos.cryptography.SigningThreshold threshold, com.hellblazer.delos.cryptography.JohnHancock signature, java.io.InputStream is) {
            return true;
        }

        @Override
        public boolean verify(com.hellblazer.delos.cryptography.JohnHancock signature, java.io.InputStream is) {
            return true;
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
