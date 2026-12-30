/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz.camera;

import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.simulation.viz.camera.CameraDoor.Refusal;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Who gets in at a camera server ({@link CameraDoor}, {@link CameraTickets}). */
class CameraDoorTest {

    private static final byte[] KEY = "a secret of thirty-two characters".getBytes();

    @Test
    void thereIsRoomForSoManyInAllAndSoManyFromOneAddress() {
        var door = new CameraDoor(3, 2, null, List.of());
        assertNull(door.enter("a", null, "192.0.2.1", null));
        assertNull(door.enter("b", null, "192.0.2.1", null));
        assertEquals(Refusal.ADDRESS, door.enter("c", null, "192.0.2.1", null));
        door.leave("c");
        assertEquals(Refusal.ADDRESS, door.enter("d", null, "192.0.2.1", null), "one that was not in frees no place");
        assertNull(door.enter("e", null, "192.0.2.2", null));
        assertEquals(Refusal.FULL, door.enter("f", null, "192.0.2.3", null));
        door.leave("a");
        door.leave("a");
        assertNull(door.enter("g", null, "192.0.2.1", null));
        assertEquals(Refusal.FULL, door.enter("h", null, "192.0.2.3", null), "one left, though it was said twice");
    }

    @Test
    void anIPv6NetworkIsOneAddress() {
        var door = new CameraDoor(9, 1, null, List.of());
        assertNull(door.enter("a", null, "2001:db8:1:2::1", null));
        assertEquals(Refusal.ADDRESS, door.enter("b", null, "2001:db8:1:2:ffff::7", null));
        assertNull(door.enter("c", null, "2001:db8:1:3::1", null));
    }

    @Test
    void onlyAKnownProxySaysWhomItForwards() {
        var door = new CameraDoor(9, 1, null, List.of("192.0.2.9"));
        assertNull(door.enter("a", null, "192.0.2.9", "198.51.100.1"));
        assertNull(door.enter("b", null, "192.0.2.9", "198.51.100.2"));
        assertEquals(Refusal.ADDRESS, door.enter("c", null, "192.0.2.9", "203.0.113.5, 198.51.100.2"), "the browser made up the first");
        assertNull(door.enter("d", null, "192.0.2.8", "203.0.113.6"));
        assertEquals(Refusal.ADDRESS, door.enter("e", null, "192.0.2.8", "203.0.113.7"), "not a proxy we know");
        assertThrows(IllegalArgumentException.class, () -> new CameraDoor(9, 1, null, List.of("proxy.example.org")));
    }

    @Test
    void aTicketIsGoodAtEveryServerUntilItsTime() {
        var clock = new TestClock(1_000_000L);
        var ticket = new CameraTickets(KEY, clock).issue(Duration.ofHours(1));
        var door = new CameraDoor(9, 9, new CameraTickets(KEY, clock), List.of());
        assertNull(door.enter("a", ticket, "192.0.2.1", null));
        assertNull(door.enter("b", ticket, "192.0.2.2", null), "it can be passed on");
        clock.setTime(1_000_000L + 3_599_000L);
        assertNull(door.enter("c", ticket, "192.0.2.1", null));
        clock.setTime(1_000_000L + 3_600_000L);
        assertEquals(Refusal.TICKET, door.enter("d", ticket, "192.0.2.1", null));
    }

    @Test
    void whatIsNotATicketOpensNothing() {
        var clock = new TestClock(1_000_000L);
        var tickets = new CameraTickets(KEY, clock);
        var ticket = tickets.issue(Duration.ofHours(1));
        var until = ticket.substring(0, ticket.indexOf('.'));
        var signature = ticket.substring(ticket.indexOf('.') + 1);
        assertTrue(tickets.valid(ticket));
        for (var wrong : new String[] { null, "", ".", "4600", "x." + signature, until + ".", until + "." + signature + "A",
                                        until + "9." + signature, "." + signature, until + "." + signature.toLowerCase() }) {
            assertFalse(tickets.valid(wrong), () -> "let in: " + wrong);
        }
        assertFalse(new CameraTickets("another secret, thirty-two or more".getBytes(), clock).valid(ticket));
        assertThrows(IllegalArgumentException.class, () -> new CameraTickets("short".getBytes(), clock));
    }
}
