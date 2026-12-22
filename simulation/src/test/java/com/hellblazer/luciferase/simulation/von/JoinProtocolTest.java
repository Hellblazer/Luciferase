package com.hellblazer.luciferase.simulation.von;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import javax.vecmath.Point3d;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * TDD tests for VON JOIN Protocol - LOCAL MODE.
 * <p>
 * These tests validate the LOCAL-ONLY protocol implementation using
 * SpatialNeighborIndex for single-JVM operation. For distributed P2P
 * testing, see {@link ManagerTest} and {@link P2PProtocolIntegrationTest}.
 * <p>
 * The JOIN protocol enables new bubbles to enter the VON overlay network.
 * Tests validate:
 * - Entry via any Fireflies member
 * - Greedy routing to acceptor (closest bubble)
 * - Neighbor list transfer
 * - Sync establishment with neighbors
 * - Performance requirement: JOIN latency < 100ms
 * <p>
 * LOCAL MODE vs P2P MODE:
 * - Local: Uses SpatialNeighborIndex for direct neighbor lookup
 * - P2P: Uses Transport for network communication (Bubble)
 *
 * @author hal.hildebrand
 */
public class JoinProtocolTest {

    private static final byte SPATIAL_LEVEL = 10;
    private static final long TARGET_FRAME_MS = 10;
    private static final float AOI_RADIUS = 50.0f;
    private static final float BOUNDARY_BUFFER = 10.0f;

    private SpatialNeighborIndex index;
    private JoinProtocol joinProtocol;
    private List<Event> capturedEvents;

    @BeforeEach
    public void setup() {
        index = new SpatialNeighborIndex(AOI_RADIUS, BOUNDARY_BUFFER);
        capturedEvents = new ArrayList<>();
        joinProtocol = new JoinProtocol(index, capturedEvents::add);
    }

    /**
     * Test 1: Entry via any Fireflies member
     * <p>
     * Validates: join() can be initiated from any existing bubble
     */
    @Test
    public void testJoinViaFirefliesMember() {
        // Create an existing bubble as entry point
        var entryBubble = createBubble(new Point3f(50.0f, 50.0f, 50.0f), 100);
        var entryNode = wrapBubble(entryBubble);
        index.insert(entryNode);

        // Create joiner at a different position
        var joinerBubble = createBubble(new Point3f(10.0f, 10.0f, 10.0f), 100);
        var joiner = wrapBubble(joinerBubble);

        capturedEvents.clear();

        // JOIN via entry point
        joinProtocol.join(joiner, joiner.position());

        // Verify joiner was added to index
        assertNotNull(index.get(joiner.id()), "Joiner should be in index after JOIN");

        // Verify JOIN event was emitted
        assertTrue(capturedEvents.stream()
                       .anyMatch(e -> e instanceof Event.Join &&
                                     ((Event.Join) e).nodeId().equals(joiner.id())),
                  "JOIN event should be emitted");
    }

    /**
     * Test 2: Greedy routing to closest bubble (acceptor)
     * <p>
     * Validates: findAcceptor() routes to closest bubble to join position
     */
    @Test
    public void testRouteToAcceptor() {
        // Create 3 existing bubbles. A bubble's bounds are the box of its entities (Luciferase-59ui2), so the three
        // bubbles' bounds do not overlap each other or the joiner's. The joiner is linked to the closest bubble (the
        // acceptor) and to the bubbles within the AOI radius (50) of it: the acceptor is the only one of the three.
        var bubble1 = createBubble(new Point3f(100.0f, 100.0f, 100.0f), 100);
        var bubble2 = createBubble(new Point3f(20.0f, 20.0f, 20.0f), 100);  // Closest
        var bubble3 = createBubble(new Point3f(200.0f, 200.0f, 200.0f), 100);

        var node1 = wrapBubble(bubble1);
        var node2 = wrapBubble(bubble2);
        var node3 = wrapBubble(bubble3);
        index.insert(node1);
        index.insert(node2);
        index.insert(node3);

        // Joiner wants to join near (10, 10, 10)
        var joiner = createBubble(new Point3f(10.0f, 10.0f, 10.0f), 100);
        var joinerNode = wrapBubble(joiner);

        assertSame(node2, index.findClosestTo(joinerNode.position()), "bubble2 is the closest acceptor");

        // Perform join
        joinProtocol.join(joinerNode, joinerNode.position());

        // The closest bubble (the acceptor) is the joiner's only neighbour, and the link is bidirectional
        assertEquals(Set.of(bubble2.id()), joinerNode.neighbors(),
                     "The joiner links to the closest bubble, not to the bubbles 90 and 190 units away");
        assertTrue(node2.neighbors().contains(joiner.id()), "Acceptor must list the joiner");
        assertFalse(node1.neighbors().contains(joiner.id()), "A bubble outside the AOI radius is not told of the joiner");
        assertFalse(node3.neighbors().contains(joiner.id()), "A bubble outside the AOI radius is not told of the joiner");
    }

    /**
     * Test 3: New bubble receives neighbor list from acceptor
     * <p>
     * Validates: Acceptor sends list of overlapping/nearby bubbles
     */
    @Test
    public void testAcceptorSendsNeighborList() {
        // Create cluster of 5 bubbles in same region
        for (int i = 0; i < 5; i++) {
            var bubble = createBubble(new Point3f(50.0f + i, 50.0f + i, 50.0f), 100);
            index.insert(wrapBubble(bubble));
        }

        // Joiner joins in same region
        var joiner = createBubble(new Point3f(52.0f, 52.0f, 50.0f), 100);
        var joinerNode = wrapBubble(joiner);

        joinProtocol.join(joinerNode, joinerNode.position());

        // Verify joiner received neighbor list
        assertTrue(joinerNode.neighbors().size() > 0,
                  "Joiner should have received neighbors from acceptor");
    }

    /**
     * Test 4: Neighbors receive JOIN notification
     * <p>
     * Validates: Existing bubbles are notified of new joiner
     */
    @Test
    public void testNewBubbleEstablishesSync() {
        // Create existing bubble
        var existingBubble = createBubble(new Point3f(50.0f, 50.0f, 50.0f), 100);
        var existingNode = wrapBubble(existingBubble);
        index.insert(existingNode);

        // Track events for existing bubble
        List<Event> existingEvents = new ArrayList<>();
        var existingWithEvents = new BubbleNode(existingBubble, existingEvents::add);
        index.insert(existingWithEvents);  // Replace with event-tracking wrapper

        // Joiner joins nearby (7 units from the existing bubble's centroid, inside the AOI radius, bounds apart)
        var joiner = createBubble(new Point3f(55.0f, 55.0f, 55.0f), 100);
        var joinerNode = wrapBubble(joiner);

        joinProtocol.join(joinerNode, joinerNode.position());

        // The existing bubble was notified of the joiner (JOIN event) and lists it as a neighbour
        assertTrue(existingEvents.stream().anyMatch(e -> e instanceof Event.Join j && j.nodeId().equals(joiner.id())),
                   "Existing bubble must receive a JOIN notification for the joiner");
        assertTrue(existingWithEvents.neighbors().contains(joiner.id()),
                   "Existing bubble's neighbour list must include the joiner");
        assertEquals(Set.of(existingBubble.id()), joinerNode.neighbors(),
                     "Joiner must list exactly the existing bubble");
    }

    /**
     * Test 5: JOIN latency < 100ms (performance test)
     * <p>
     * Validates: Performance requirement for JOIN protocol
     */
    @Test
    @Tag("performance")
    public void testJoinLatencyUnder100ms() {
        // Create 10-bubble cluster
        for (int i = 0; i < 10; i++) {
            var bubble = createBubble(new Point3f(50.0f + i * 10, 50.0f, 50.0f), 100);
            index.insert(wrapBubble(bubble));
        }

        // Measure JOIN latency
        var joiner = createBubble(new Point3f(55.0f, 50.0f, 50.0f), 100);
        var joinerNode = wrapBubble(joiner);

        long start = System.nanoTime();
        joinProtocol.join(joinerNode, joinerNode.position());
        long latencyNs = System.nanoTime() - start;

        double latencyMs = latencyNs / 1_000_000.0;

        assertTrue(latencyMs < 100.0,
                  String.format("JOIN latency %.2fms should be < 100ms", latencyMs));
    }

    /**
     * Test 6: Solo bubble (first bubble in overlay)
     * <p>
     * Validates: JOIN works when index is empty
     */
    @Test
    public void testJoinWithNoNeighbors() {
        // Empty index - first bubble joining
        var joiner = createBubble(new Point3f(50.0f, 50.0f, 50.0f), 100);
        var joinerNode = wrapBubble(joiner);

        capturedEvents.clear();

        joinProtocol.join(joinerNode, joinerNode.position());

        // Verify joiner was added to index
        assertNotNull(index.get(joiner.id()), "Solo joiner should be in index");

        // Verify no neighbors (solo bubble)
        assertEquals(0, joinerNode.neighbors().size(),
                    "Solo bubble should have no neighbors");

        // Verify JOIN event was emitted
        assertTrue(capturedEvents.stream()
                       .anyMatch(e -> e instanceof Event.Join),
                  "JOIN event should be emitted for solo bubble");
    }

    /**
     * Test 7: Join existing 10-bubble cluster
     * <p>
     * Validates: JOIN integrates correctly with large cluster
     */
    @Test
    public void testJoinWithExistingCluster() {
        // Create 10-bubble cluster
        List<Node> cluster = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            var bubble = createBubble(
                new Point3f(50.0f + i * 5, 50.0f + i * 5, 50.0f),
                100
            );
            var node = wrapBubble(bubble);
            index.insert(node);
            cluster.add(node);
        }

        // Joiner joins in middle of cluster
        var joiner = createBubble(new Point3f(75.0f, 75.0f, 50.0f), 100);
        var joinerNode = wrapBubble(joiner);

        capturedEvents.clear();

        joinProtocol.join(joinerNode, joinerNode.position());

        // Verify joiner was added
        assertNotNull(index.get(joiner.id()), "Joiner should be in index");
        assertEquals(11, index.size(), "Index should have 11 bubbles after join");

        // Verify joiner has at least one neighbor from cluster
        assertFalse(joinerNode.neighbors().isEmpty(), "Joiner should be connected to cluster");
        for (var node : cluster) {
            assertEquals(joinerNode.neighbors().contains(node.id()), node.neighbors().contains(joiner.id()),
                         "the connection is known at both ends: " + node.id());
        }
    }

    /**
     * Test 8: Duplicate JOIN prevented (idempotent)
     * <p>
     * Validates: Joining same bubble twice is idempotent
     */
    @Test
    public void testDuplicateJoinPrevented() {
        var joiner = createBubble(new Point3f(50.0f, 50.0f, 50.0f), 100);
        var joinerNode = wrapBubble(joiner);

        // First join
        joinProtocol.join(joinerNode, joinerNode.position());
        assertEquals(1, index.size(), "Index should have 1 bubble after first join");

        // Second join (duplicate)
        joinProtocol.join(joinerNode, joinerNode.position());

        // Verify idempotent - still only 1 bubble
        assertEquals(1, index.size(),
                    "Duplicate join should not create duplicate entry");
    }

    /**
     * A bubble holds no bounds until it holds an entity (Luciferase-59ui2): an empty joiner links to its acceptor and
     * to the bubbles within the AOI radius of the join position, and does not throw on its null bounds.
     */
    @Test
    public void testEmptyJoinerLinksToAcceptorAndAoiNeighboursOnly() {
        var near = wrapBubble(createBubble(new Point3f(60.0f, 60.0f, 60.0f), 10));
        var alsoNear = wrapBubble(createBubble(new Point3f(80.0f, 60.0f, 60.0f), 10));
        var far = wrapBubble(createBubble(new Point3f(400.0f, 400.0f, 400.0f), 10));
        index.insert(near);
        index.insert(alsoNear);
        index.insert(far);

        var empty = new EnhancedBubble(UUID.randomUUID(), SPATIAL_LEVEL, TARGET_FRAME_MS);
        var emptyNode = wrapBubble(empty);
        assertNull(emptyNode.bounds(), "premise: an empty bubble has no bounds");

        joinProtocol.join(emptyNode, new Point3d(65.0, 60.0, 60.0));

        assertEquals(Set.of(near.id(), alsoNear.id()), emptyNode.neighbors());
        assertFalse(far.neighbors().contains(empty.id()), "a bubble 400 units away is not linked");
    }

    /**
     * A bubble whose bounds overlap the joiner's is a neighbour though its centroid is outside the AOI radius.
     */
    @Test
    public void testBoundsOverlapLinksBeyondTheAoiRadius() {
        var acceptor = wrapBubble(createBubble(new Point3f(12.0f, 12.0f, 12.0f), 10));
        // A spread bubble: entities at 10 and 200, so its box covers the joiner's and its centroid (105) is 130 units
        // from the join position
        var spread = new EnhancedBubble(UUID.randomUUID(), SPATIAL_LEVEL, TARGET_FRAME_MS);
        spread.addEntity("s1", new Point3f(10.0f, 10.0f, 10.0f), new Object());
        spread.addEntity("s2", new Point3f(200.0f, 200.0f, 200.0f), new Object());
        var spreadNode = wrapBubble(spread);
        var far = wrapBubble(createBubble(new Point3f(900.0f, 900.0f, 900.0f), 10));
        index.insert(acceptor);
        index.insert(spreadNode);
        index.insert(far);

        var joiner = wrapBubble(createBubble(new Point3f(10.0f, 10.0f, 10.0f), 10));
        assertTrue(joiner.bounds().overlaps(spread.bounds()), "premise: the boxes overlap");
        assertTrue(joiner.position().distance(spreadNode.position()) > AOI_RADIUS, "premise: outside the AOI radius");

        joinProtocol.join(joiner, joiner.position());

        assertEquals(Set.of(acceptor.id(), spread.id()), joiner.neighbors());
        assertFalse(far.neighbors().contains(joiner.id()));
    }

    /**
     * The acceptor is the joiner's neighbour whatever its distance and bounds: the closest site of the overlay is
     * always one (the VON rule), so a joiner that has only far, non-overlapping bubbles around still joins the graph.
     */
    @Test
    public void testTheAcceptorIsLinkedEvenOutsideTheAoiWithBoundsApart() {
        var far = wrapBubble(createBubble(new Point3f(300.0f, 300.0f, 300.0f), 10));
        index.insert(far);
        var joiner = wrapBubble(createBubble(new Point3f(10.0f, 10.0f, 10.0f), 10));
        assertTrue(joiner.position().distance(far.position()) > AOI_RADIUS, "premise: outside the AOI radius");
        assertFalse(joiner.bounds().overlaps(far.bounds()), "premise: bounds apart");

        joinProtocol.join(joiner, joiner.position());

        assertEquals(Set.of(far.id()), joiner.neighbors(), "the only bubble, the acceptor, is the neighbour");
        assertTrue(far.neighbors().contains(joiner.id()), "and the link is both ways");
    }

    /** An acceptor that holds no entity has no bounds and sits at the origin; the join must still link to it. */
    @Test
    public void testAnEmptyAcceptorIsLinked() {
        var empty = new EnhancedBubble(UUID.randomUUID(), SPATIAL_LEVEL, TARGET_FRAME_MS);
        var emptyNode = wrapBubble(empty);
        assertNull(emptyNode.bounds(), "premise: an empty bubble has no bounds");
        index.insert(emptyNode);
        var joiner = wrapBubble(createBubble(new Point3f(300.0f, 300.0f, 300.0f), 10));

        joinProtocol.join(joiner, joiner.position());

        assertEquals(Set.of(empty.id()), joiner.neighbors(), "the empty acceptor is the neighbour");
        assertTrue(emptyNode.neighbors().contains(joiner.id()), "and the link is both ways");
    }

    // ========== Helper Methods ==========

    /**
     * Create a bubble with entities at a position.
     */
    private EnhancedBubble createBubble(Point3f center, int entityCount) {
        var bubble = new EnhancedBubble(UUID.randomUUID(), SPATIAL_LEVEL, TARGET_FRAME_MS);
        var content = new Object();

        for (int i = 0; i < entityCount; i++) {
            float x = Math.max(1.0f, center.x + (i % 10) * 0.1f);
            float y = Math.max(1.0f, center.y + (i / 10) * 0.1f);
            float z = Math.max(1.0f, center.z);
            bubble.addEntity("entity-" + i, new Point3f(x, y, z), content);
        }

        return bubble;
    }

    /**
     * Wrap EnhancedBubble as Node.
     */
    private Node wrapBubble(EnhancedBubble bubble) {
        return new BubbleNode(bubble, event -> {});  // No-op event handler
    }
}
