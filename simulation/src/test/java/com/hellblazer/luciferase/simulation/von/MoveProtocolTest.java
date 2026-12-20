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
 * TDD tests for VON MOVE Protocol - LOCAL MODE.
 * <p>
 * These tests validate the LOCAL-ONLY protocol implementation using
 * SpatialNeighborIndex for single-JVM operation. For distributed P2P
 * testing, see {@link ManagerTest} and {@link P2PProtocolIntegrationTest}.
 * <p>
 * The MOVE protocol handles bubble position updates in the VON overlay.
 * Tests validate:
 * - Neighbor notification on position change
 * - Boundary crossing detection and new neighbor discovery
 * - Out-of-range neighbor removal
 * - Performance requirement: MOVE notification < 50ms
 * <p>
 * LOCAL MODE vs P2P MODE:
 * - Local: Uses SpatialNeighborIndex for k-NN neighbor discovery
 * - P2P: Uses Transport for broadcast to known neighbors (Bubble)
 *
 * @author hal.hildebrand
 */
public class MoveProtocolTest {

    private static final byte SPATIAL_LEVEL = 10;
    private static final long TARGET_FRAME_MS = 10;
    private static final float AOI_RADIUS = 50.0f;
    private static final float BOUNDARY_BUFFER = 10.0f;

    private SpatialNeighborIndex index;
    private MoveProtocol moveProtocol;
    private List<Event> capturedEvents;

    @BeforeEach
    public void setup() {
        index = new SpatialNeighborIndex(AOI_RADIUS, BOUNDARY_BUFFER);
        capturedEvents = new ArrayList<>();
        moveProtocol = new MoveProtocol(index, capturedEvents::add, AOI_RADIUS);
    }

    /**
     * Test 1: All neighbors receive notification
     * <p>
     * Validates: move() notifies all current neighbors
     */
    @Test
    public void testMoveNotifiesNeighbors() {
        // Create mover bubble
        var mover = createBubble(new Point3f(50.0f, 50.0f, 50.0f), 100);
        var moverNode = wrapBubbleWithEvents(mover);
        index.insert(moverNode);

        // Create 3 neighbor bubbles
        List<BubbleNode> neighbors = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            var neighborBubble = createBubble(new Point3f(50.0f + i * 10, 50.0f, 50.0f), 100);
            var neighborNode = wrapBubbleWithEvents(neighborBubble);
            index.insert(neighborNode);

            // Establish neighbor relationship
            moverNode.addNeighbor(neighborNode.id());
            neighborNode.addNeighbor(moverNode.id());
            neighbors.add(neighborNode);
        }

        capturedEvents.clear();

        // Move to new position
        Point3d newPosition = new Point3d(55.0, 55.0, 55.0);
        moveProtocol.move(moverNode, newPosition);

        // Verify MOVE event was emitted
        assertTrue(capturedEvents.stream()
                       .anyMatch(e -> e instanceof Event.Move &&
                                     ((Event.Move) e).nodeId().equals(moverNode.id())),
                  "MOVE event should be emitted");
    }

    /**
     * Test 2: Triggers new neighbor discovery on boundary crossing
     * <p>
     * Validates: Moving near boundary triggers k-NN search
     */
    @Test
    public void testMoveBoundaryCrossing() {
        // Create mover at origin
        var mover = createBubble(new Point3f(10.0f, 10.0f, 10.0f), 100);
        var moverNode = wrapBubble(mover);
        index.insert(moverNode);

        // Create distant bubble (outside AOI)
        var distantBubble = createBubble(new Point3f(100.0f, 100.0f, 100.0f), 100);
        var distantNode = wrapBubble(distantBubble);
        index.insert(distantNode);

        assertTrue(moverNode.neighbors().isEmpty(), "Distant bubble (about 156 units away) is outside the AOI");

        // Move mover closer to distant bubble (crossing boundary): its centroid is about (100.45, 100.45, 100),
        // so from (80, 80, 80) the distance is sqrt(2 * 20.45^2 + 20^2), about 35.2 <= AOI_RADIUS (50)
        Point3d newPosition = new Point3d(80.0, 80.0, 80.0);
        moveProtocol.move(moverNode, newPosition);

        assertEquals(Set.of(distantBubble.id()), moverNode.neighbors(),
                     "Boundary crossing must discover the distant bubble as a neighbour");
        assertTrue(distantNode.neighbors().contains(mover.id()), "Link must be bidirectional");
    }

    /**
     * Test 3: k-NN finds new neighbor after move
     * <p>
     * Validates: New neighbors discovered via spatial proximity
     */
    @Test
    public void testMoveDiscoverNewNeighbor() {
        // Create mover
        var mover = createBubble(new Point3f(10.0f, 10.0f, 10.0f), 100);
        var moverNode = wrapBubble(mover);
        index.insert(moverNode);

        // Create potential neighbor within AOI distance
        var nearbyBubble = createBubble(new Point3f(40.0f, 40.0f, 40.0f), 100);
        var nearbyNode = wrapBubble(nearbyBubble);
        index.insert(nearbyNode);

        assertEquals(0, moverNode.neighbors().size(), "Should start with no neighbors");

        // Move mover closer to nearby bubble (within AOI)
        Point3d newPosition = new Point3d(35.0, 35.0, 35.0);
        moveProtocol.move(moverNode, newPosition);

        // Nearby centroid is about (40.45, 40.45, 40): distance from (35, 35, 35) is about 9.2 <= AOI_RADIUS
        assertEquals(Set.of(nearbyBubble.id()), moverNode.neighbors(),
                     "Move should discover the nearby bubble as the only neighbour");
        assertTrue(nearbyNode.neighbors().contains(mover.id()), "Link must be bidirectional");
    }

    /**
     * Test 4: Out-of-range neighbor removed
     * <p>
     * Validates: Neighbors outside AOI are dropped
     */
    @Test
    public void testMoveDropOutOfRangeNeighbor() {
        // Create mover
        var mover = createBubble(new Point3f(50.0f, 50.0f, 50.0f), 100);
        var moverNode = wrapBubble(mover);
        index.insert(moverNode);

        // Create neighbor within AOI
        var neighbor = createBubble(new Point3f(60.0f, 60.0f, 60.0f), 100);
        var neighborNode = wrapBubble(neighbor);
        index.insert(neighborNode);

        // Establish neighbor relationship
        moverNode.addNeighbor(neighborNode.id());
        neighborNode.addNeighbor(moverNode.id());

        assertEquals(1, moverNode.neighbors().size(), "Should have 1 neighbor");

        // Move mover far away (beyond AOI + buffer)
        Point3d farPosition = new Point3d(200.0, 200.0, 200.0);
        moveProtocol.move(moverNode, farPosition);

        // Neighbor centroid is about (60.45, 60.45, 60): distance from (200, 200, 200) is far beyond AOI + 10
        assertTrue(moverNode.neighbors().isEmpty(), "Out-of-range neighbor must be dropped from the mover");
        assertFalse(neighborNode.neighbors().contains(mover.id()), "Mover must be dropped from the neighbor too");
    }

    /**
     * Test 5: MOVE notification latency < 50ms (performance test)
     * <p>
     * Validates: Performance requirement for MOVE protocol
     */
    @Test
    @Tag("performance")
    public void testMoveLatencyUnder50ms() {
        // Create cluster of 10 bubbles
        var mover = createBubble(new Point3f(50.0f, 50.0f, 50.0f), 100);
        var moverNode = wrapBubble(mover);
        index.insert(moverNode);

        // Add 9 neighbors
        for (int i = 0; i < 9; i++) {
            var neighborBubble = createBubble(
                new Point3f(50.0f + i * 5, 50.0f, 50.0f),
                100
            );
            var neighborNode = wrapBubble(neighborBubble);
            index.insert(neighborNode);

            moverNode.addNeighbor(neighborNode.id());
            neighborNode.addNeighbor(moverNode.id());
        }

        // Measure MOVE latency
        Point3d newPosition = new Point3d(55.0, 55.0, 55.0);

        long start = System.nanoTime();
        moveProtocol.move(moverNode, newPosition);
        long latencyNs = System.nanoTime() - start;

        double latencyMs = latencyNs / 1_000_000.0;

        assertTrue(latencyMs < 50.0,
                  String.format("MOVE latency %.2fms should be < 50ms", latencyMs));
    }

    /**
     * Test 6: Multiple moves efficient (batched notification)
     * <p>
     * Validates: Sequential moves don't accumulate overhead
     */
    @Test
    public void testMoveBatchedNotification() {
        var mover = createBubble(new Point3f(50.0f, 50.0f, 50.0f), 100);
        var moverNode = wrapBubble(mover);
        index.insert(moverNode);

        capturedEvents.clear();

        // Perform 10 sequential moves
        for (int i = 1; i <= 10; i++) {
            Point3d newPos = new Point3d(50.0 + i, 50.0 + i, 50.0);
            moveProtocol.move(moverNode, newPos);
        }

        // Verify 10 MOVE events emitted
        long moveEventCount = capturedEvents.stream()
            .filter(e -> e instanceof Event.Move)
            .count();

        assertEquals(10, moveEventCount, "Should emit one MOVE event per move");
    }

    /**
     * Test 7: Centroid recalculation correct after entity movement
     * <p>
     * Validates: Bubble centroid updates when entities move
     */
    @Test
    public void testMoveCentroidShift() {
        var mover = createBubble(new Point3f(50.0f, 50.0f, 50.0f), 100);
        var moverNode = wrapBubble(mover);
        index.insert(moverNode);

        Point3d initialCentroid = moverNode.position();
        assertNotNull(initialCentroid, "Initial centroid should exist");

        // Simulate entity movement causing centroid shift
        // Note: In real scenario, entities move within bubble
        // For this test, we validate the move protocol accepts position changes
        Point3d newCentroid = new Point3d(55.0, 55.0, 55.0);
        moveProtocol.move(moverNode, newCentroid);

        // Verify MOVE event contains new position
        var moveEvent = capturedEvents.stream()
            .filter(e -> e instanceof Event.Move)
            .map(e -> (Event.Move) e)
            .filter(e -> e.nodeId().equals(moverNode.id()))
            .findFirst()
            .orElse(null);

        assertNotNull(moveEvent, "MOVE event should be emitted");
        assertEquals(newCentroid, moveEvent.newPosition(),
                    "MOVE event should contain new centroid");
    }

    /**
     * Test 8: NC (Neighbor Consistency) maintained after move
     * <p>
     * Validates: Neighbor Consistency metric stays high after position updates
     */
    @Test
    public void testMovePreservesNeighborConsistency() {
        // Create 5-bubble cluster
        List<Node> cluster = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            var bubble = createBubble(
                new Point3f(50.0f + i * 10, 50.0f, 50.0f),
                100
            );
            var node = wrapBubble(bubble);
            index.insert(node);
            cluster.add(node);
        }

        // Establish neighbor relationships
        for (int i = 0; i < cluster.size(); i++) {
            for (int j = i + 1; j < cluster.size(); j++) {
                cluster.get(i).addNeighbor(cluster.get(j).id());
                cluster.get(j).addNeighbor(cluster.get(i).id());
            }
        }

        // Move one bubble slightly
        Node mover = cluster.get(0);
        int initialNeighborCount = mover.neighbors().size();

        Point3d newPosition = new Point3d(52.0, 52.0, 50.0);
        moveProtocol.move(mover, newPosition);

        // Verify neighbor consistency preserved
        // NC = known neighbors / actual neighbors
        // Should remain close to initial value
        int finalNeighborCount = mover.neighbors().size();

        // Allow some variation due to boundary effects
        assertTrue(Math.abs(finalNeighborCount - initialNeighborCount) <= 2,
                  "Neighbor count should remain relatively stable after small move");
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
    private BubbleNode wrapBubble(EnhancedBubble bubble) {
        return new BubbleNode(bubble, event -> {});  // No-op event handler
    }

    /**
     * Wrap EnhancedBubble as Node with event capture.
     */
    private BubbleNode wrapBubbleWithEvents(EnhancedBubble bubble) {
        return new BubbleNode(bubble, capturedEvents::add);
    }

    /** A join links by the index's radius, so a move may not use another one. */
    @Test
    public void testARadiusDifferentFromTheIndexCannotBeBuilt() {
        assertThrows(IllegalArgumentException.class,
                     () -> new MoveProtocol(index, capturedEvents::add, AOI_RADIUS + 1.0f));
        assertDoesNotThrow(() -> new MoveProtocol(index, capturedEvents::add, AOI_RADIUS));
        // The two-argument form takes the index's radius
        var fromIndex = new MoveProtocol(index, capturedEvents::add);
        assertTrue(fromIndex.toString().contains("aoiRadius=" + String.format("%.2f", AOI_RADIUS)));
    }
}
