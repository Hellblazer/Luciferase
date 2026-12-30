/*
 * Copyright (c) 2025 Hal Hildebrand. All rights reserved.
 */
package com.hellblazer.luciferase.simulation.ghost;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.ExternalBubbleTracker;
import com.hellblazer.luciferase.simulation.ghost.GhostLayerHealth;
import com.hellblazer.luciferase.simulation.von.BubbleNode;
import com.hellblazer.luciferase.simulation.von.SpatialNeighborIndex;
import com.hellblazer.luciferase.simulation.von.Event;
import javax.vecmath.Point3d;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfEnvironmentVariable;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for GhostSyncVONIntegration - wires ghost sync into VON protocols.
 * <p>
 * GhostSyncVONIntegration implements the VON "watchmen" pattern where ghost layer enables distributed
 * bubble discovery without global registry. It coordinates:
 * - VON JOIN: Initialize ghost relationships with existing neighbors
 * - VON MOVE: Update ghost zones when bubble moves
 * - VON LEAVE: Clean up ghost state when bubble leaves
 * - Ghost-based discovery: Learn about new neighbors via ghost arrivals
 * <p>
 * The integration validates Phase 3's core thesis: ghost layer + VON protocols = fully distributed
 * animation with no global state.
 *
 * @author hal.hildebrand
 */
class GhostSyncVONIntegrationTest {

    // Simple EntityID implementation for testing
    static class TestEntityID implements EntityID {
        private final String id;

        TestEntityID(String id) {
            this.id = id;
        }

        @Override
        public String toDebugString() {
            return id;
        }

        @Override
        public int compareTo(EntityID other) {
            return id.compareTo(other.toDebugString());
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof TestEntityID other)) return false;
            return id.equals(other.id);
        }

        @Override
        public int hashCode() {
            return id.hashCode();
        }
    }

    private EnhancedBubble bubble;
    private BubbleNode vonNode;
    private BubbleGhostManager<TestEntityID, String> ghostManager;
    private SpatialNeighborIndex neighborIndex;
    private GhostSyncVONIntegration integration;
    private ServerRegistry serverRegistry;
    private InMemoryGhostChannel<TestEntityID, String> ghostChannel;
    private SameServerOptimizer optimizer;
    private List<Event> capturedEvents;

    @BeforeEach
    void setUp() {
        bubble = new EnhancedBubble(UUID.randomUUID(), (byte) 5, 16);
        capturedEvents = new ArrayList<>();

        // Create VON node with event capture
        vonNode = new BubbleNode(bubble, capturedEvents::add);

        // Create spatial index
        neighborIndex = new SpatialNeighborIndex(10.0f, 2.0f);
        neighborIndex.insert(vonNode);

        // Create ghost manager components
        serverRegistry = new ServerRegistry();
        serverRegistry.registerBubble(bubble.id(), UUID.randomUUID());

        ghostChannel = new InMemoryGhostChannel<>();
        optimizer = new SameServerOptimizer(serverRegistry);
        optimizer.registerLocalBubble(bubble);

        var externalBubbleTracker = new ExternalBubbleTracker();
        var ghostLayerHealth = new GhostLayerHealth();

        ghostManager = new BubbleGhostManager<>(
            bubble,
            serverRegistry,
            ghostChannel,
            optimizer,
            externalBubbleTracker,
            ghostLayerHealth
        );

        // Create integration
        integration = new GhostSyncVONIntegration(vonNode, ghostManager, neighborIndex, id -> true);
    }

    @Test
    void testVONJoinInitializesGhostRelationships() {
        // Setup: Add 3 neighbors to bubble before JOIN
        var neighbor1 = UUID.randomUUID();
        var neighbor2 = UUID.randomUUID();
        var neighbor3 = UUID.randomUUID();

        bubble.addVonNeighbor(neighbor1);
        bubble.addVonNeighbor(neighbor2);
        bubble.addVonNeighbor(neighbor3);

        // Execute JOIN
        integration.onVONJoin();

        // Verify: All neighbors should be registered with ghost manager
        // (We can't directly verify this without exposing internal state,
        // but we can verify that the neighbors are tracked)
        assertEquals(3, vonNode.neighbors().size());
        assertTrue(vonNode.neighbors().contains(neighbor1));
        assertTrue(vonNode.neighbors().contains(neighbor2));
        assertTrue(vonNode.neighbors().contains(neighbor3));
    }

    @Test
    void testGhostTriggersVONDiscovery() {
        // Create a neighbor bubble
        var neighborBubble = new EnhancedBubble(UUID.randomUUID(), (byte) 5, 16);
        var neighborNode = new BubbleNode(neighborBubble, e -> {});
        neighborIndex.insert(neighborNode);

        // Neighbor is NOT in VON neighbors yet
        assertFalse(vonNode.neighbors().contains(neighborBubble.id()));

        // Simulate ghost arrival from neighbor
        integration.onGhostBatchReceived(neighborBubble.id());

        // Verify: Neighbor discovered via ghost layer
        assertTrue(vonNode.neighbors().contains(neighborBubble.id()),
                   "Ghost arrival should trigger VON neighbor discovery");
    }

    @Test
    void testBoundaryNeighborPattern() {
        // AOI radius 10, boundary buffer 2: a neighbour 11 away is in the boundary band
        var neighbor1Bubble = new EnhancedBubble(UUID.randomUUID(), (byte) 5, 16);
        var neighbor1Node = new BubbleNode(neighbor1Bubble, e -> {});
        bubble.addEntity("here", new javax.vecmath.Point3f(1.0f, 1.0f, 1.0f), null);
        neighbor1Bubble.addEntity("there", new javax.vecmath.Point3f(12.0f, 1.0f, 1.0f), null);
        neighborIndex.insert(neighbor1Node);

        assertTrue(neighborIndex.isBoundaryNeighbor(vonNode, neighbor1Node));
        assertFalse(vonNode.neighbors().contains(neighbor1Bubble.id()), "nothing has arrived from it yet");

        integration.onGhostBatchReceived(neighbor1Bubble.id());

        assertTrue(vonNode.neighbors().contains(neighbor1Bubble.id()));
    }

    @Test
    void testVONMoveTriggersGhostUpdate() {
        // Create a nearby neighbor
        var neighborBubble = new EnhancedBubble(UUID.randomUUID(), (byte) 5, 16);
        var neighborNode = new BubbleNode(neighborBubble, e -> {});
        neighborIndex.insert(neighborNode);

        // Initial neighbor count
        int initialNeighborCount = vonNode.neighbors().size();

        // Simulate MOVE to new position (near neighbor)
        var np = neighborNode.position();
        var newPosition = new javax.vecmath.Point3d(np.x + 1.0, np.y + 1.0, np.z + 1.0);
        integration.onVONMove(newPosition);

        // Verify: MOVE may discover new neighbors if bounds overlap
        // (Actual discovery depends on spatial proximity and bounds)
        int finalNeighborCount = vonNode.neighbors().size();
        assertTrue(finalNeighborCount >= initialNeighborCount,
                   "MOVE should not remove neighbors without explicit LEAVE");
    }

    @Test
    void testVONLeaveRemovesGhosts() {
        // Setup: Add neighbors and initialize ghost relationships
        var neighbor1 = UUID.randomUUID();
        var neighbor2 = UUID.randomUUID();

        bubble.addVonNeighbor(neighbor1);
        bubble.addVonNeighbor(neighbor2);
        integration.onVONJoin();

        assertEquals(2, vonNode.neighbors().size());

        // Execute LEAVE
        integration.onVONLeave();

        // Verify: Neighbors should be removed
        assertEquals(0, vonNode.neighbors().size(),
                     "LEAVE should remove all neighbors");
    }

    @Test
    void testNCIntegration() {
        // NC (Neighbor Consistency) metric starts at 1.0 (perfect)
        float initialNC = ghostManager.getNeighborConsistency();
        assertEquals(1.0f, initialNC, 0.01f);

        // Add neighbors
        var neighbor1 = UUID.randomUUID();
        var neighbor2 = UUID.randomUUID();

        bubble.addVonNeighbor(neighbor1);
        bubble.addVonNeighbor(neighbor2);
        integration.onVONJoin();

        // Simulate ghost reception from neighbors
        integration.onGhostBatchReceived(neighbor1);
        integration.onGhostBatchReceived(neighbor2);

        // NC should remain high (all neighbors sending ghosts)
        float finalNC = ghostManager.getNeighborConsistency();
        assertTrue(finalNC >= 0.0f && finalNC <= 1.0f,
                   "NC should be in valid range [0,1]");
    }

    @Test
    void testNoGlobalRegistry() {
        // Verify architecture constraint: no global registry used
        assertTrue(integration.usesDistributedDiscovery(),
                   "Integration must use distributed discovery only");

        // All neighbor discovery should be via:
        // 1. Ghost arrivals (onGhostBatchReceived)
        // 2. Spatial queries (neighborIndex)
        // 3. VON protocol events
        // NO centralized bubble registry

        // Verify by checking that neighbors are discovered incrementally
        assertEquals(0, vonNode.neighbors().size(), "Should start with no neighbors");

        // Discover via ghost
        var newNeighbor = UUID.randomUUID();
        integration.onGhostBatchReceived(newNeighbor);

        assertEquals(1, vonNode.neighbors().size(),
                     "Neighbor discovered via ghost (no global registry)");
    }

    @Test
    void testNewNeighborFromGhost() {
        // Start with no neighbors
        assertEquals(0, vonNode.neighbors().size());

        // Simulate ghost arrival from unknown bubble
        var unknownBubble = UUID.randomUUID();
        integration.onGhostBatchReceived(unknownBubble);

        // Verify: Unknown bubble discovered as new neighbor
        assertTrue(vonNode.neighbors().contains(unknownBubble),
                   "Ghost from unknown bubble should create new neighbor");
        assertEquals(1, vonNode.neighbors().size());

        // Second ghost from same bubble should not duplicate
        integration.onGhostBatchReceived(unknownBubble);
        assertEquals(1, vonNode.neighbors().size(),
                     "Duplicate ghost should not create duplicate neighbor");
    }

    @Test
    void testGhostArrivalsFromNonMembersAreIgnored() {
        var members = new java.util.HashSet<UUID>();
        var gated = new GhostSyncVONIntegration(vonNode, ghostManager, neighborIndex, members::contains);

        var stranger = UUID.randomUUID();
        gated.onGhostBatchReceived(stranger);
        assertFalse(vonNode.neighbors().contains(stranger), "an id that is not a member never becomes a neighbor");
        assertEquals(0, vonNode.neighbors().size());

        var member = UUID.randomUUID();
        members.add(member);
        gated.onGhostBatchReceived(member);
        assertTrue(vonNode.neighbors().contains(member), "a member is admitted");
    }

    /**
     * A node at a fixed position, registered in the spatial index. The test's own bubble sits at the origin; the AOI
     * radius is 10 and the boundary buffer 2, so a node at distance 11 is a boundary neighbor.
     */
    private UUID boundaryNeighborAt(double x, double y, double z) {
        var origin = vonNode.position();
        var node = new FixedNode(UUID.randomUUID(),
                                 new javax.vecmath.Point3d(origin.x + x, origin.y + y, origin.z + z));
        neighborIndex.insert(node);
        assertTrue(neighborIndex.isBoundaryNeighbor(vonNode, node), "precondition: the node is a boundary neighbor");
        return node.id();
    }

    private static final class FixedNode implements com.hellblazer.luciferase.simulation.von.Node {
        private final UUID id;
        private final javax.vecmath.Point3d position;

        FixedNode(UUID id, javax.vecmath.Point3d position) {
            this.id = id;
            this.position = position;
        }

        @Override public UUID id() { return id; }
        @Override public javax.vecmath.Point3d position() { return position; }
        @Override public com.hellblazer.luciferase.simulation.bubble.BubbleBounds bounds() { return null; }
        @Override public java.util.Set<UUID> neighbors() { return java.util.Set.of(); }
        @Override public void notifyMove(com.hellblazer.luciferase.simulation.von.Node neighbor) { }
        @Override public void notifyLeave(com.hellblazer.luciferase.simulation.von.Node neighbor) { }
        @Override public void notifyJoin(com.hellblazer.luciferase.simulation.von.Node neighbor) { }
        @Override public void addNeighbor(UUID neighborId) { }
        @Override public void removeNeighbor(UUID neighborId) { }
    }

    @Test
    void testAMoveDoesNotAdmitANonMemberAndDoesAdmitAMember() {
        var members = new java.util.HashSet<UUID>();
        var gated = new GhostSyncVONIntegration(vonNode, ghostManager, neighborIndex, members::contains);
        var candidate = boundaryNeighborAt(11, 0, 0);
        var here = new javax.vecmath.Point3d(vonNode.position());

        gated.onVONMove(here);
        assertFalse(vonNode.neighbors().contains(candidate),
                    "a boundary neighbor that is not a member never becomes a neighbor, on the move path as on the arrival path");

        members.add(candidate);
        gated.onVONMove(here);
        assertTrue(vonNode.neighbors().contains(candidate),
                   "the same candidate, once it is a member, is admitted: the first result was the membership check's");
    }

    @Test
    void testAMoveCannotGrowTheNeighborTablePastItsBound() {
        var bounded = new GhostSyncVONIntegration(vonNode, ghostManager, neighborIndex, id -> true, 1, Clock.system());
        var first = boundaryNeighborAt(11, 0, 0);
        var second = boundaryNeighborAt(0, 11, 0);
        var here = new javax.vecmath.Point3d(vonNode.position());

        bounded.onVONMove(here);

        assertEquals(1, vonNode.neighbors().size(), "two boundary neighbors in range, a table bound of one");
        assertTrue(vonNode.neighbors().contains(first) || vonNode.neighbors().contains(second));
    }

    @SuppressWarnings("unchecked")
    private static BubbleGhostManager<TestEntityID, String> mockManager() {
        return org.mockito.Mockito.mock(BubbleGhostManager.class);
    }

    @Test
    void testTheManagerIsNotCalledWhileTheAdmissionLockIsHeld() throws Exception {
        var manager = mockManager();
        var gated = new GhostSyncVONIntegration(vonNode, manager, neighborIndex, id -> true);
        var other = UUID.randomUUID();
        var finishedInside = new java.util.concurrent.atomic.AtomicBoolean();
        var first = new java.util.concurrent.atomic.AtomicBoolean(true);
        org.mockito.Mockito.doAnswer(invocation -> {
            if (first.compareAndSet(true, false)) {
                // the manager, called from inside an admission, admits another id from a second thread and waits for it
                var thread = Thread.ofVirtual().start(() -> gated.onGhostBatchReceived(other));
                thread.join(10_000);
                // read here: once the manager returns, a lock held across it is released and the thread ends anyway
                finishedInside.set(!thread.isAlive());
            }
            return null;
        }).when(manager).onVONNeighborAdded(org.mockito.ArgumentMatchers.any());

        gated.onGhostBatchReceived(UUID.randomUUID());

        assertTrue(finishedInside.get(), "the second admission finished while the manager was running: the lock was free");
        assertTrue(vonNode.neighbors().contains(other));
    }

    @Test
    void testConcurrentMovesCannotExceedTheBound() throws Exception {
        var manager = mockManager();
        int bound = 3;
        var bounded = new GhostSyncVONIntegration(vonNode, manager, neighborIndex, id -> true, bound, Clock.system());
        for (int i = 0; i < 8; i++) {
            boundaryNeighborAt(11, 0, 0);
        }
        var here = new javax.vecmath.Point3d(vonNode.position());
        int threads = 8;
        var start = new java.util.concurrent.CountDownLatch(1);
        var done = new java.util.concurrent.CountDownLatch(threads);
        for (int i = 0; i < threads; i++) {
            Thread.ofVirtual().start(() -> {
                try {
                    start.await();
                    bounded.onVONMove(here);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(30, java.util.concurrent.TimeUnit.SECONDS));

        assertEquals(bound, vonNode.neighbors().size(), "eight candidates, eight movers, a bound of three");
        org.mockito.Mockito.verify(manager, org.mockito.Mockito.times(bound))
                           .onVONNeighborAdded(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void testALeaveWaitsForAnAdmissionInProgressAndRemovesItsNeighbor() throws Exception {
        var manager = mockManager();
        var member = UUID.randomUUID();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var gated = new GhostSyncVONIntegration(vonNode, manager, neighborIndex, id -> {
            entered.countDown();
            try {
                assertTrue(release.await(60, java.util.concurrent.TimeUnit.SECONDS), "timed out");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return true;
        });
        var admission = Thread.ofVirtual().start(() -> gated.onGhostBatchReceived(member));
        assertTrue(entered.await(30, java.util.concurrent.TimeUnit.SECONDS), "the admission is inside its lock");

        var leave = Thread.ofVirtual().start(gated::onVONLeave);
        leave.join(200);
        assertTrue(leave.isAlive(), "the leave waits for the admission that holds the lock");

        release.countDown();
        admission.join(60_000);
        assertFalse(admission.isAlive(), "thread did not finish");
        leave.join(60_000);
        assertFalse(leave.isAlive(), "thread did not finish");

        assertTrue(vonNode.neighbors().isEmpty(), "the admission came wholly before the leave, so the leave removed it");
        var order = org.mockito.Mockito.inOrder(manager);
        order.verify(manager).onVONNeighborAdded(member);
        order.verify(manager, org.mockito.Mockito.atLeastOnce()).onVONNeighborRemoved(member);
    }

    @Test
    void testAMemberIsAdmittedAfterAttackersTriedToFillTheTable() {
        var members = new java.util.HashSet<UUID>();
        var gated = new GhostSyncVONIntegration(vonNode, ghostManager, neighborIndex, members::contains, 3,
                                                Clock.system());
        for (int i = 0; i < 1000; i++) {
            gated.onGhostBatchReceived(UUID.randomUUID());   // fresh ids from the network, none of them members
        }
        assertEquals(0, vonNode.neighbors().size(), "non-members cannot occupy the table");

        var realMember = UUID.randomUUID();
        members.add(realMember);
        gated.onGhostBatchReceived(realMember);
        assertTrue(vonNode.neighbors().contains(realMember), "the real neighbor is not locked out");
    }

    @Test
    void testGhostArrivalsCannotGrowTheNeighborTablePastItsBound() {
        // Luciferase-06ujn backstop: even members cannot grow the table past maxNeighbors
        var bounded = new GhostSyncVONIntegration(vonNode, ghostManager, neighborIndex, id -> true, 3, Clock.system());
        var known = new ArrayList<UUID>();
        for (int i = 0; i < 3; i++) {
            known.add(UUID.randomUUID());
            bounded.onGhostBatchReceived(known.get(i));
        }
        assertEquals(3, vonNode.neighbors().size(), "the table fills to its bound");

        for (int i = 0; i < 50; i++) {
            bounded.onGhostBatchReceived(UUID.randomUUID());
        }
        assertEquals(3, vonNode.neighbors().size(), "unknown senders past the bound are ignored");

        bounded.onGhostBatchReceived(known.get(0));   // a known neighbor is still accepted, not an error
        assertEquals(3, vonNode.neighbors().size());
        assertTrue(vonNode.neighbors().containsAll(known), "the neighbors admitted first are kept");
    }

    @Test
    void testConcurrentArrivalsCannotExceedTheBound() throws Exception {
        var bounded = new GhostSyncVONIntegration(vonNode, ghostManager, neighborIndex, id -> true, 5, Clock.system());
        int threads = 8;
        var start = new java.util.concurrent.CountDownLatch(1);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        try {
            var done = new ArrayList<java.util.concurrent.Future<?>>();
            for (int t = 0; t < threads; t++) {
                done.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < 200; i++) {
                        bounded.onGhostBatchReceived(UUID.randomUUID());
                    }
                    return null;
                }));
            }
            start.countDown();
            for (var f : done) {
                f.get(30, java.util.concurrent.TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(5, vonNode.neighbors().size(), "the check and the add are one step: never more than the bound");
    }

    @Test
    void testFullTableIsLoggedAtMostOncePerInterval() {
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(GhostSyncVONIntegration.class);
        logger.addAppender(appender);
        try {
            var clock = new TestClock(1_000L);
            var bounded = new GhostSyncVONIntegration(vonNode, ghostManager, neighborIndex, id -> true, 1, clock);
            bounded.onGhostBatchReceived(UUID.randomUUID());   // fills the table
            for (int i = 0; i < 100; i++) {
                bounded.onGhostBatchReceived(UUID.randomUUID());
            }
            assertEquals(1, warnings(appender), "a flood of refused arrivals logs once, not once per arrival");

            clock.advance(GhostSyncVONIntegration.FULL_TABLE_LOG_INTERVAL_MILLIS);
            bounded.onGhostBatchReceived(UUID.randomUUID());
            assertEquals(2, warnings(appender), "the next interval logs again");
        } finally {
            logger.detachAppender(appender);
        }
    }

    private static long warnings(ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> a) {
        return a.list.stream().filter(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN).count();
    }

    @Test
    void testNeighborBoundMustBePositive() {
        assertThrows(IllegalArgumentException.class,
                     () -> new GhostSyncVONIntegration(vonNode, ghostManager, neighborIndex, id -> true, 0,
                                                       Clock.system()));
        assertThrows(IllegalArgumentException.class,
                     () -> new GhostSyncVONIntegration(vonNode, ghostManager, neighborIndex, id -> true, -1,
                                                       Clock.system()));
    }
}
