/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.simulation.von;

import com.hellblazer.luciferase.simulation.bubble.BubbleBounds;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3d;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The index keeps no Tetree mirror (Luciferase-ilong): a node may sit at any finite position, negative coordinates
 * included, and queries follow the node's position as it is now with nothing to update in the index.
 */
@Timeout(60)
class SpatialNeighborIndexNoMirrorTest {

    /** A node whose position the test moves. Counts the notifications it gets. */
    private static final class PointNode implements Node {
        private final UUID id = UUID.randomUUID();
        private final Set<UUID> neighbors = new java.util.HashSet<>();
        final List<UUID> moveNotices = new ArrayList<>();
        volatile Point3d position;

        PointNode(double x, double y, double z) {
            position = new Point3d(x, y, z);
        }

        @Override public UUID id() { return id; }
        @Override public Point3d position() { return position; }
        @Override public BubbleBounds bounds() { return null; }
        @Override public Set<UUID> neighbors() { return neighbors; }
        @Override public void notifyMove(Node neighbor) { moveNotices.add(neighbor.id()); }
        @Override public void notifyLeave(Node neighbor) { neighbors.remove(neighbor.id()); }
        @Override public void notifyJoin(Node neighbor) { neighbors.add(neighbor.id()); }
        @Override public void addNeighbor(UUID neighborId) { neighbors.add(neighborId); }
        @Override public void removeNeighbor(UUID neighborId) { neighbors.remove(neighborId); }
    }

    private final SpatialNeighborIndex index = new SpatialNeighborIndex(50f, 10f);

    @Test
    void aNodeAtNegativeCoordinatesCanBeInsertedAndFound() {
        var node = new PointNode(-5, -5, -5);
        index.insert(node);

        assertSame(node, index.findClosestTo(new Point3d(0, 0, 0)));
        assertEquals(List.of(node), index.findKNearest(new Point3d(-6, -6, -6), 3));
        assertEquals(List.of(node), index.findWithinRadius(new Point3d(-5, -5, -5), 1f));
        assertSame(node, index.get(node.id()));
        index.remove(node.id());
        assertNull(index.get(node.id()));
    }

    @Test
    void queriesFollowANodeThatMovedWithNoIndexUpdate() {
        var a = new PointNode(10, 10, 10);
        var b = new PointNode(100, 100, 100);
        index.insert(a);
        index.insert(b);
        var query = new Point3d(40, 40, 40);
        assertSame(a, index.findClosestTo(query));

        a.position = new Point3d(300, 300, 300);   // no call to the index
        assertSame(b, index.findClosestTo(query), "the scan reads the node's position as it is now");

        a.position = new Point3d(-20, 40, 40);     // and negative
        assertSame(a, index.findClosestTo(query));
    }

    @Test
    void aMoveToANegativeCoordinateNotifiesNeighboursAndEmitsTheMoveEvent() {
        var events = new ArrayList<Event>();
        var protocol = new MoveProtocol(index, events::add, 50f);
        var mover = new PointNode(10, 10, 10);
        var neighbour = new PointNode(20, 10, 10);
        index.insert(mover);
        index.insert(neighbour);
        mover.addNeighbor(neighbour.id());
        neighbour.addNeighbor(mover.id());

        var target = new Point3d(-3, -3, -3);
        mover.position = target;
        protocol.move(mover, target);   // used to throw IllegalArgumentException from the Tetree mirror

        assertEquals(List.of(mover.id()), neighbour.moveNotices, "the neighbour was notified");
        assertEquals(1, events.stream().filter(e -> e instanceof Event.Move m && m.nodeId().equals(mover.id())
                                                    && m.newPosition().equals(target)).count());
    }

    @Test
    void aJoinAtANegativeCoordinateWorks() {
        var events = new ArrayList<Event>();
        var protocol = new JoinProtocol(index, events::add);
        var first = new PointNode(-10, -10, -10);
        var second = new PointNode(-8, -10, -10);

        protocol.join(first, first.position());
        protocol.join(second, second.position());

        assertEquals(2, index.size());
        assertTrue(second.neighbors().contains(first.id()), "the second joiner links to the first, its acceptor");
        assertTrue(first.neighbors().contains(second.id()));
    }
}
