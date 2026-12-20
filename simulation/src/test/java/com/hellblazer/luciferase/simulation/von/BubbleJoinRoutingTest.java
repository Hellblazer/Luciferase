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

import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.bubble.BubbleBounds;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentCaptor;

import javax.vecmath.Point3d;
import javax.vecmath.Point3f;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code Bubble.initiateJoin} routes on the position it is asked for, not on its own bounds. A bubble that holds no
 * entity has no bounds (Luciferase-59ui2), and routing on them found no acceptor for it.
 */
@Timeout(60)
class BubbleJoinRoutingTest {

    // A fine level: a cell is 8 units, so positions a few hundred apart are in different tetrahedra
    private static final byte LEVEL = 18;

    @Test
    void anEmptyBubbleRoutesAJoinOnTheTargetPosition() {
        var transport = mock(Transport.class);
        var acceptor = new Transport.MemberInfo(UUID.randomUUID(), "acceptor:1");
        when(transport.routeToKey(any())).thenReturn(acceptor);
        var bubble = new Bubble(UUID.randomUUID(), LEVEL, 16L, transport);
        assertNull(bubble.bounds(), "premise: no entity, no bounds");

        var target = new Point3d(300, 400, 500);
        assertTrue(bubble.initiateJoin(target), "an empty bubble can join at a position");

        var key = ArgumentCaptor.forClass(TetreeKey.class);
        verify(transport).routeToKey(key.capture());
        var expected = BubbleBounds.fromEntityPositions(List.of(new Point3f(300f, 400f, 500f)), LEVEL).rootKey();
        assertEquals(expected, key.getValue(), "routed on the tetrahedron that holds the target position");
        verify(transport).sendToNeighbor(any(UUID.class), any(Message.class));
    }

    @Test
    void aBubbleWithEntitiesRoutesOnTheTargetNotOnItsOwnBounds() {
        var transport = mock(Transport.class);
        when(transport.routeToKey(any())).thenReturn(new Transport.MemberInfo(UUID.randomUUID(), "acceptor:1"));
        var bubble = new Bubble(UUID.randomUUID(), LEVEL, 16L, transport);
        bubble.addEntity("e1", new Point3f(10f, 10f, 10f), new Object());
        var ownKey = bubble.bounds().rootKey();

        assertTrue(bubble.initiateJoin(new Point3d(900, 900, 900)));

        var key = ArgumentCaptor.forClass(TetreeKey.class);
        verify(transport).routeToKey(key.capture());
        assertNotEquals(ownKey, key.getValue(), "the position asked for is far from this bubble's entities");
    }

    /** VON positions may be negative (Luciferase-ilong); the Tetree cannot hold one, so the route is the cell at 0 on that axis. */
    @Test
    void aNegativeTargetRoutesToTheNearestCellAndStillJoins() {
        var transport = mock(Transport.class);
        when(transport.routeToKey(any())).thenReturn(new Transport.MemberInfo(UUID.randomUUID(), "acceptor:1"));
        var bubble = new Bubble(UUID.randomUUID(), LEVEL, 16L, transport);

        assertTrue(bubble.initiateJoin(new Point3d(-50, 400, -3)), "a negative position is a valid VON position");

        var key = ArgumentCaptor.forClass(TetreeKey.class);
        verify(transport).routeToKey(key.capture());
        var expected = BubbleBounds.fromEntityPositions(List.of(new Point3f(0f, 400f, 0f)), LEVEL).rootKey();
        assertEquals(expected, key.getValue(), "routed on the cell at 0 on the negative axes");
        verify(transport).sendToNeighbor(any(UUID.class), any(Message.class));
    }

    /** A coordinate past the Tetree's domain routes to the nearest cell, the one at its edge, as a negative one routes to 0. */
    @Test
    void aTargetBeyondTheDomainRoutesToTheEdgeCell() {
        var transport = mock(Transport.class);
        when(transport.routeToKey(any())).thenReturn(new Transport.MemberInfo(UUID.randomUUID(), "acceptor:1"));
        var bubble = new Bubble(UUID.randomUUID(), LEVEL, 16L, transport);

        assertTrue(bubble.initiateJoin(new Point3d(2.5e9, 1, 1)), "routed, not refused");

        var key = ArgumentCaptor.forClass(TetreeKey.class);
        verify(transport).routeToKey(key.capture());
        float edge = Math.nextDown((float) com.hellblazer.luciferase.lucien.Constants.lengthAtLevel((byte) 0));
        var expected = BubbleBounds.fromEntityPositions(List.of(new Point3f(edge, 1f, 1f)), LEVEL).rootKey();
        assertEquals(expected, key.getValue(), "the cell at the edge of the domain on that axis");
        var root = BubbleBounds.fromEntityPositions(List.of(new Point3f(0f, 0f, 0f)), LEVEL).rootKey();
        assertNotEquals(root, key.getValue(), "not the fallback root cell the unclamped position fell back to");
    }

    @Test
    void aNonFinitePositionHasNoAcceptor() {
        var transport = mock(Transport.class);
        when(transport.routeToKey(any())).thenReturn(new Transport.MemberInfo(UUID.randomUUID(), "acceptor:1"));
        var bubble = new Bubble(UUID.randomUUID(), LEVEL, 16L, transport);

        assertFalse(bubble.initiateJoin(new Point3d(Double.NaN, 1, 1)), "NaN has no nearest cell");
        assertFalse(bubble.initiateJoin(new Point3d(1, Double.POSITIVE_INFINITY, 1)), "infinity has none");
        assertFalse(bubble.initiateJoin(new Point3d(1, 1, Double.NEGATIVE_INFINITY)), "nor does negative infinity");
        verify(transport, org.mockito.Mockito.never()).routeToKey(any());
        verify(transport, org.mockito.Mockito.never()).sendToNeighbor(any(UUID.class), any(Message.class));
    }
}
