package com.hellblazer.luciferase.simulation.von;

import com.hellblazer.luciferase.simulation.bubble.*;

import javax.vecmath.Point3d;

import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/**
 * VON JOIN Protocol implementation.
 * <p>
 * Enables new bubbles to join the VON (Voronoi Overlay Network) overlay.
 * The protocol follows these steps:
 * <ol>
 *   <li>Contact entry point (any Fireflies member)</li>
 *   <li>Route to acceptor (closest bubble to join position)</li>
 *   <li>Receive neighbor list from acceptor</li>
 *   <li>Establish sync with neighbors</li>
 *   <li>Notify neighbors of new bubble</li>
 * </ol>
 * <p>
 * Key Architectural Points:
 * - Uses spatial index for routing (NO Voronoi)
 * - Greedy forwarding to closest bubble
 * - Neighbors: the acceptor, the bubbles within the AOI radius of the join position, and the bubbles whose bounds
 *   overlap the joiner's (see {@code simulation/doc/NC_MONITORING_STRATEGY.md} and {@link MoveProtocol})
 * - Performance target: JOIN latency < 100ms
 * <p>
 * Thread-safe: {@link #join(Node, Point3d)} runs under a per-protocol lock so
 * concurrent join attempts see a consistent view of the index between the
 * neighbor-discovery and self-insertion steps. Without this serialisation,
 * two joiners landing simultaneously could each look for neighbours in the
 * index BEFORE either has inserted into it, so neither sees the other as a neighbor — producing a permanent
 * bidirectional-link gap detected by neighbor-consistency (NC) metrics.
 * Observed: {@code IntegrationTest.testConcurrentJoinsHandled} on M4 Max ran
 * NC = 0.43 deterministically under the old unsynchronised implementation
 * (Luciferase-x0t). Joins are per-bubble-lifecycle events (not per-tick), so
 * the serialisation cost is negligible at production rates.
 *
 * @author hal.hildebrand
 */
public class JoinProtocol {

    private final SpatialNeighborIndex index;
    private final Consumer<Event> eventEmitter;
    private final Object joinLock = new Object();

    /**
     * Create a JOIN protocol handler.
     *
     * @param index        Spatial neighbor index
     * @param eventEmitter Callback for VON events
     */
    public JoinProtocol(SpatialNeighborIndex index, Consumer<Event> eventEmitter) {
        this.index = Objects.requireNonNull(index, "index cannot be null");
        this.eventEmitter = Objects.requireNonNull(eventEmitter, "eventEmitter cannot be null");
    }

    /**
     * Execute JOIN protocol for a new bubble.
     * <p>
     * Steps:
     * 1. Find acceptor (closest existing bubble)
     * 2. Get neighbor list: the acceptor, the bubbles within the AOI radius, and the bubbles with overlapping bounds
     * 3. Add neighbors to joiner
     * 4. Notify neighbors of new joiner
     * 5. Add joiner to index
     * 6. Emit JOIN event
     *
     * @param joiner   Bubble joining the overlay
     * @param position Join position (bubble centroid)
     */
    public void join(Node joiner, Point3d position) {
        Objects.requireNonNull(joiner, "joiner cannot be null");
        Objects.requireNonNull(position, "position cannot be null");

        // Serialise concurrent joins so steps 1-5 below see a consistent index.
        // Without this, two concurrent joiners each look for neighbours in the index before
        // either inserts, miss each other, and form a permanent neighbor-link
        // gap (see class JavaDoc / Luciferase-x0t).
        synchronized (joinLock) {
            // Check if already in index (idempotent)
            if (index.get(joiner.id()) != null) {
                return;  // Already joined
            }

            // Step 1: Route to acceptor (closest bubble)
            Node acceptor = findAcceptor(joiner, position);

            // Step 2: Get neighbor list from acceptor
            Set<Node> neighbors = getNeighborList(joiner, acceptor, position);

            // Step 3 & 4: Establish bidirectional neighbor relationships
            for (Node neighbor : neighbors) {
                // Add neighbor to joiner's list
                joiner.addNeighbor(neighbor.id());

                // Notify neighbor of new joiner
                neighbor.notifyJoin(joiner);

                // Add joiner to neighbor's list
                neighbor.addNeighbor(joiner.id());
            }

            // Step 5: Add joiner to index
            index.insert(joiner);

            // Step 6: Emit JOIN event (still under lock to preserve emit order
            // relative to index state — event consumers may snapshot the index)
            eventEmitter.accept(new Event.Join(joiner.id(), position));
        }
    }

    /**
     * Find acceptor bubble for joiner.
     * <p>
     * Uses greedy routing to find closest bubble to join position.
     * If index is empty, joiner becomes the first (solo) bubble.
     *
     * @param joiner   Joining bubble
     * @param position Join position
     * @return Acceptor bubble (closest to position) or joiner if solo
     */
    private Node findAcceptor(Node joiner, Point3d position) {
        // Find closest bubble to join position
        Node closest = index.findClosestTo(position);

        // If index is empty, joiner is the first (solo) bubble
        return closest != null ? closest : joiner;
    }

    /**
     * Get neighbor list for joiner from acceptor.
     * <p>
     * A joiner's neighbours are the acceptor (the closest existing bubble, always), every bubble whose centroid lies
     * within the index's AOI radius of the join position, and every bubble whose bounds overlap the joiner's. This
     * replaces Voronoi "enclosing neighbors" calculation.
     * <p>
     * The first two are the VON rule: NC (neighbour consistency) counts the bubbles within the AOI radius by centroid
     * ({@code simulation/doc/NC_MONITORING_STRATEGY.md}), and the closest site is always a neighbour. {@link
     * MoveProtocol#move} keeps the same rule as a bubble moves, adding bubbles within the AOI radius and dropping
     * neighbours beyond the AOI radius plus its buffer, so a link made here only by overlapping bounds is dropped on
     * the joiner's first move if the other bubble's centroid is that far away.
     * <p>
     * Bounds are the box of a bubble's entities (Luciferase-59ui2), so overlap alone links a joiner only to bubbles
     * that share space with it. Bounds used to start at the level root cell, so every pair overlapped and a joiner
     * linked to every bubble, near or far. A joiner that holds no entity has no bounds and links by the acceptor and
     * the AOI rule alone.
     *
     * @param joiner   Joining bubble
     * @param acceptor Acceptor bubble
     * @param position Join position
     * @return Set of neighbors
     */
    private Set<Node> getNeighborList(Node joiner, Node acceptor, Point3d position) {
        // If joiner is solo (acceptor == joiner), return empty set
        if (acceptor.id().equals(joiner.id())) {
            return Set.of();
        }

        var neighbors = new HashSet<Node>();
        neighbors.add(acceptor);
        neighbors.addAll(index.findWithinRadius(position, index.aoiRadius()));

        // Find all bubbles with overlapping bounds
        var joinerBounds = joiner.bounds();
        if (joinerBounds != null) {
            neighbors.addAll(index.findOverlapping(joinerBounds));
        }
        // The joiner is not in the index yet (join returns early if it is), so it is not among these
        return neighbors;
    }

    @Override
    public String toString() {
        return String.format("JoinProtocol{indexSize=%d}", index.size());
    }
}
